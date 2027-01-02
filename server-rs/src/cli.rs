//! The commands, which are the Python server's.

use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::process::ExitCode;
use std::sync::Arc;
use std::time::{Duration, Instant};

use rusqlite::{Connection, OpenFlags};
use serde_json::{Value, json};

use crate::config::{self, Config};
use crate::manifest::Manifest;
use crate::recovery::{each_file, is_unfinished};
use crate::util::{self, hash_token};
use crate::{App, Fail, Result, db, http, log, routes};

const HELP: &str = "\
The Shared World sync server.

  shared-world-server serve [--host 127.0.0.1] [--port 5000]
  shared-world-server tune                       show the settings for this machine, and why
  shared-world-server create-user ID [--display-name NAME]
  shared-world-server list-users
  shared-world-server rotate-token ID            replace a user's token
  shared-world-server delete-user ID
  shared-world-server grant-admin ID             let a user open the dashboard
  shared-world-server revoke-admin ID
  shared-world-server gc-objects                 delete files that nothing needs, while the server is stopped
  shared-world-server backup FOLDER [--force]    works while the server runs
  shared-world-server restore FOLDER [--force]   stop the server first

The data is in the folder that SHARED_WORLD_DATA names, or ./dev-data.
docs/tuning.md and server-rs/README.md list the other settings.";

/// What a command was given: names, and options with or without a value.
struct Args {
    names: Vec<String>,
    options: Vec<(String, String)>,
}

impl Args {
    fn parse(
        raw: impl Iterator<Item = String>,
        flags: &[&str],
        valued: &[&str],
        names: usize,
    ) -> std::result::Result<Args, String> {
        let mut out = Args { names: Vec::new(), options: Vec::new() };
        let mut raw = raw;
        while let Some(arg) = raw.next() {
            let (name, value) = match arg.split_once('=') {
                Some((name, value)) if arg.starts_with("--") => (name.to_owned(), Some(value.to_owned())),
                _ => (arg.clone(), None),
            };
            if flags.contains(&&*name) && value.is_none() {
                out.options.push((name, String::new()));
            } else if valued.contains(&&*name) {
                let value = value.or_else(|| raw.next()).ok_or(format!("{name} needs a value"))?;
                out.options.push((name, value));
            } else if arg.starts_with("--") || out.names.len() == names {
                return Err(format!("unexpected argument: {arg}"));
            } else {
                out.names.push(arg);
            }
        }
        if out.names.len() < names { Err("something is missing; see --help".into()) } else { Ok(out) }
    }

    fn option(&self, name: &str) -> Option<&str> {
        self.options.iter().rev().find(|(n, _)| n == name).map(|(_, v)| &**v)
    }
}

pub fn main() -> ExitCode {
    let mut raw = std::env::args().skip(1);
    let command = raw.next().unwrap_or_default();
    let (flags, valued, names): (&[&str], &[&str], usize) = match &*command {
        "serve" => (&[], &["--host", "--port"], 0),
        "tune" | "list-users" | "gc-objects" | "routes" => (&[], &[], 0),
        "create-user" => (&[], &["--display-name"], 1),
        "delete-user" | "rotate-token" | "grant-admin" | "revoke-admin" => (&[], &[], 1),
        "backup" | "restore" => (&["--force"], &[], 1),
        "--version" | "-V" => {
            println!("shared-world-server {}", crate::VERSION);
            return ExitCode::SUCCESS;
        }
        "--help" | "-h" | "help" => {
            println!("{HELP}");
            return ExitCode::SUCCESS;
        }
        _ => {
            eprintln!("{HELP}");
            return ExitCode::from(2);
        }
    };
    let set_up = Args::parse(raw, flags, valued, names).and_then(|args| Ok((args, App::new(Config::load()?))));
    let (args, app) = match set_up {
        Ok(ready) => ready,
        Err(message) => {
            eprintln!("{message}");
            return ExitCode::from(2);
        }
    };
    #[cfg(feature = "test-hooks")]
    if let Some(time) = std::env::var("TEST_CLOCK").ok().and_then(|t| t.parse::<f64>().ok()) {
        util::set_clock(time as i64);
    }
    let force = args.option("--force").is_some();
    let name = args.names.first().map_or("", |n| &**n);
    let result = match &*command {
        "serve" => serve(app, &args),
        "tune" => tune(&app),
        "routes" => {
            print!("{}", routes::list());
            Ok(())
        }
        "create-user" => create_user(&app, name, args.option("--display-name").unwrap_or(name)),
        "list-users" => list_users(&app),
        "delete-user" => delete_user(&app, name),
        "rotate-token" => rotate_token(&app, name),
        "grant-admin" => set_admin(&app, name, true),
        "revoke-admin" => set_admin(&app, name, false),
        "gc-objects" => gc_objects(&app),
        "backup" => backup(&app, name, force),
        _ => restore(&app, name, force),
    };
    match result {
        Ok(()) => ExitCode::SUCCESS,
        Err(Fail::Http(_, message)) => {
            eprintln!("{message}");
            ExitCode::FAILURE
        }
        Err(e) => {
            eprintln!("{command} failed: {e}");
            ExitCode::FAILURE
        }
    }
}

/// Ends a command with a message.
fn stop<T>(message: impl Into<String>) -> Result<T> {
    Err(Fail::Http(1, message.into()))
}

fn serve(app: Arc<App>, args: &Args) -> Result<()> {
    let host = args.option("--host").unwrap_or("127.0.0.1").to_owned();
    let Ok(port) = args.option("--port").unwrap_or("5000").parse() else { return stop("--port must be a number") };
    let _claim = app.prepare()?;
    let cfg = &app.cfg;
    log!(
        "INFO",
        "Shared World {} (Rust). Profile {} ({}): threads={} parallel_transfers={} safe_writes={}",
        crate::VERSION,
        cfg.profile,
        cfg.reason,
        cfg.threads,
        cfg.parallel_transfers,
        cfg.safe_writes
    );
    Ok(http::serve(app, &host, port)?)
}

fn tune(app: &App) -> Result<()> {
    app.ensure_storage()?;
    let block = vec![0; 1024 * 1024];
    let mut hasher = util::Hasher::new();
    let (start, mut done) = (Instant::now(), 0);
    while start.elapsed() < Duration::from_millis(500) {
        hasher.update(&block);
        done += 1;
    }
    let speed = done as f64 / start.elapsed().as_secs_f64();

    let path = app.cfg.data.join(format!(".flush-test.{}", std::process::id()));
    let measure = || -> io::Result<f64> {
        let mut file = fs::File::create(&path)?;
        let mut times = Vec::new();
        for _ in 0..15 {
            io::Write::write_all(&mut file, &[0; 4096])?;
            let start = Instant::now();
            file.sync_all()?;
            times.push(start.elapsed().as_secs_f64() * 1000.0);
        }
        times.sort_by(f64::total_cmp);
        Ok(times[times.len() / 2])
    };
    let flush = measure();
    let _ = fs::remove_file(&path);

    let cfg = &app.cfg;
    let memory = config::memory_bytes()
        .map_or("memory unknown".into(), |m| format!("{:.1} GB memory", m as f64 / (1u64 << 30) as f64));
    let cores = std::thread::available_parallelism().map_or(1, |n| n.get());
    println!("This machine: {cores} CPU core(s), {memory}, {}", config::machine());
    println!("  checks uploads at {speed:.0} MB/s per core");
    println!("  disk confirms a write in {:.1} ms", flush?);
    println!("\nProfile: {} ({})", cfg.profile, cfg.reason);
    println!("  SHARED_WORLD_THREADS={}", cfg.threads);
    println!("  SHARED_WORLD_PARALLEL_TRANSFERS={}", cfg.parallel_transfers);
    println!("  SHARED_WORLD_SAFE_WRITES={}", cfg.safe_writes as u8);
    println!("\nTo change one, set it in the server's environment and restart.");
    println!("docs/tuning.md explains what each one costs.");
    Ok(())
}

// ------------------------------------------------------------------- users --

fn database(app: &App) -> Result<db::Db<'_>> {
    app.ensure_storage()?;
    db::init(app)?;
    app.db()
}

fn create_user(app: &App, id: &str, display: &str) -> Result<()> {
    let token = util::random_token::<32>();
    let added = db::run(
        &*database(app)?,
        "INSERT INTO users (user_id, display_name, auth_secret_hash, created_at) VALUES (?, ?, ?, ?) \
         ON CONFLICT(user_id) DO NOTHING",
        (id, display, hash_token(&token), util::now()),
    )?;
    if added == 0 {
        return stop(format!("user '{id}' already exists"));
    }
    println!("Created user '{id}' (display name: {display}).");
    println!("Token — save this, it will not be shown again:\n  {token}");
    Ok(())
}

fn list_users(app: &App) -> Result<()> {
    let users = db::rows(&*database(app)?, "SELECT user_id, display_name, created_at FROM users ORDER BY user_id", ())?;
    if users.is_empty() {
        println!("(no users registered — server is in dev mode)");
        return Ok(());
    }
    println!("{:<20} {:<20} CREATED", "USER_ID", "DISPLAY");
    for u in &users {
        let text = |name| db::text(u, name).unwrap_or_default();
        let created = util::local_time(db::number(u, "created_at").unwrap_or(0));
        println!("{:<20} {:<20} {created}", text("user_id"), text("display_name"));
    }
    Ok(())
}

/// Runs an UPDATE or DELETE that should find one user.
fn on_user(app: &App, id: &str, sql: &str, params: impl rusqlite::Params) -> Result<()> {
    if db::run(&*database(app)?, sql, params)? == 0 {
        return stop(format!("no such user: {id}"));
    }
    Ok(())
}

fn delete_user(app: &App, id: &str) -> Result<()> {
    on_user(app, id, "DELETE FROM users WHERE user_id = ?", [id])?;
    println!("deleted user '{id}' — their existing token no longer works.");
    Ok(())
}

fn rotate_token(app: &App, id: &str) -> Result<()> {
    let token = util::random_token::<32>();
    on_user(app, id, "UPDATE users SET auth_secret_hash = ? WHERE user_id = ?", (hash_token(&token), id))?;
    println!("Rotated token for '{id}'. Old token no longer works.");
    println!("New token — save this, it will not be shown again:\n  {token}");
    Ok(())
}

fn set_admin(app: &App, id: &str, admin: bool) -> Result<()> {
    on_user(app, id, "UPDATE users SET is_admin = ? WHERE user_id = ?", (admin, id))?;
    if admin {
        println!("granted admin to '{id}'. They can now sign in at /admin/login.");
    } else {
        println!("revoked admin from '{id}'. Their dashboard session ends with their next request.");
    }
    Ok(())
}

// ----------------------------------------------------------------- cleanup --

fn gc_objects(app: &App) -> Result<()> {
    app.ensure_storage()?;
    let _claim = match app.lock_data() {
        Ok(Some(claim)) => claim,
        Ok(None) => {
            return stop("The server is running. Use the Run GC button on its admin page, or stop the server first.");
        }
        Err(e) => return stop(format!("Could not check whether the server is running: {e}")),
    };
    db::init(app)?;
    app.load_index()?;
    let removed = match app.clean_up(app.cfg.gc_safety_seconds) {
        Err(Fail::Unreadable(e)) => return stop(format!("Nothing was deleted: {e}")),
        other => other?,
    };
    println!(
        "Removed {} object(s) ({:.2} MiB)",
        removed.removed_objects,
        removed.freed_object_bytes as f64 / 1048576.0
    );
    println!(
        "Removed {} manifest(s) ({:.1} KiB)",
        removed.removed_manifests,
        removed.freed_manifest_bytes as f64 / 1024.0
    );
    Ok(())
}

// ------------------------------------------------------- backup and restore --

/// Copies a folder. Skips unfinished files, and what is deleted meanwhile.
fn copy_folder(from: &Path, to: &Path) -> io::Result<()> {
    fs::create_dir_all(to)?;
    for entry in fs::read_dir(from)? {
        let entry = entry?;
        let (source, target) = (entry.path(), to.join(entry.file_name()));
        if entry.file_type()?.is_dir() {
            copy_folder(&source, &target)?;
        } else if !is_unfinished(&source) {
            match fs::copy(&source, &target) {
                Err(e) if e.kind() == io::ErrorKind::NotFound && !source.exists() => {}
                other => drop(other?),
            }
        }
    }
    Ok(())
}

fn replace_folder(from: &Path, to: &Path) -> io::Result<()> {
    if to.exists() {
        fs::remove_dir_all(to)?;
    }
    if from.exists() { copy_folder(from, to) } else { fs::create_dir(to) }
}

/// Files that the versions and autosaves in a backup need but it lacks.
fn missing_from(dest: &Path) -> Result<Vec<String>> {
    let db = Connection::open_with_flags(dest.join("shared_world.sqlite"), OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    let needed = db::rows(
        &db,
        "SELECT manifest_hash AS hash FROM world_versions \
         UNION SELECT checkpoint_manifest_hash FROM worlds WHERE checkpoint_manifest_hash IS NOT NULL",
        (),
    )?;
    let mut missing = Vec::new();
    let mut checked = std::collections::HashSet::new();
    for row in &needed {
        let name = db::text(row, "hash").unwrap_or_default();
        let path = dest.join("manifests").join(name.get(..2).unwrap_or("")).join(format!("{name}.json"));
        match fs::read(&path).ok().and_then(|raw| Manifest::objects(&raw).ok()) {
            None => missing.push(format!("{name}.json")),
            Some(objects) => {
                for hash in objects.into_iter().filter(|h| checked.insert(*h)) {
                    let name = hash.to_string();
                    if !dest.join("objects").join(&name[..2]).join(&name).exists() {
                        missing.push(name);
                    }
                }
            }
        }
    }
    Ok(missing)
}

/// Copies everything while the server may be running. Cleanup can delete files
/// during the copy that the copied database still needs, if their version was
/// dropped since. So the backup is checked, and started over if it lacks any.
fn backup(app: &App, dest: &str, force: bool) -> Result<()> {
    app.ensure_storage()?;
    let dest = std::path::absolute(dest)?;
    if dest.exists() && !force {
        return stop(format!("refusing to write into existing {}; pass --force to overwrite", dest.display()));
    }
    fs::create_dir_all(&dest)?;
    let started = util::now();
    let copy = || -> Result<Vec<String>> {
        let target = dest.join("shared_world.sqlite");
        println!("backing up DB → {}", target.display());
        // SQLite's own copy, which is consistent while others write.
        let mut out = Connection::open(&target)?;
        let source = app.db()?;
        rusqlite::backup::Backup::new(&source, &mut out)?.run_to_completion(1024, Duration::from_millis(5), None)?;
        drop(out);
        for (folder, source) in [("objects", app.objects_dir()), ("manifests", app.manifests_dir())] {
            println!("copying {folder}/ …");
            replace_folder(&source, &dest.join(folder))?;
        }
        missing_from(&dest)
    };
    let mut missing = copy()?;
    for _ in 0..2 {
        if missing.is_empty() {
            break;
        }
        println!("cleanup removed files during the copy; starting over …");
        missing = copy()?;
    }
    if let Some(first) = missing.first() {
        // Every attempt misses them, so they are gone from the server too.
        let n = missing.len();
        eprintln!("WARNING: {n} file(s) that saved versions need are missing, first: {first}");
    }
    let key = app.cfg.data.join("secret_key.bin");
    if key.exists() {
        fs::copy(key, dest.join("secret_key.bin"))?;
    }
    let count = |folder: &str| -> io::Result<usize> {
        let mut n = 0;
        each_file(&dest.join(folder), &mut |_| n += 1)?;
        Ok(n)
    };
    let (objects, manifests) = (count("objects")?, count("manifests")?);
    let about = json!({
        "format": 1,
        "source_data_dir": app.cfg.data.to_string_lossy(),
        "created_at": started,
        "object_file_count": objects,
        "manifest_file_count": manifests,
    });
    fs::write(dest.join("MANIFEST.json"), format!("{about:#}"))?;
    println!("backup complete: {objects} objects + {manifests} manifests, snapshot at {}", dest.display());
    Ok(())
}

fn restore(app: &App, source: &str, force: bool) -> Result<()> {
    let source = std::path::absolute(source)?;
    if !source.is_dir() {
        return stop(format!("backup source not found: {}", source.display()));
    }
    let Ok(about) = fs::read(source.join("MANIFEST.json")) else {
        return stop(format!("not a Shared World backup (no MANIFEST.json in {})", source.display()));
    };
    let about: Value = match serde_json::from_slice(&about) {
        Ok(about) => about,
        Err(e) => return stop(format!("MANIFEST.json is corrupt: {e}")),
    };
    if about["format"] != 1 {
        return stop(format!("unsupported backup format: {}", about["format"]));
    }
    if !source.join("shared_world.sqlite").exists() {
        return stop("missing shared_world.sqlite in backup");
    }
    let (data, db) = (&app.cfg.data, app.db_path());
    fs::create_dir_all(data)?;
    // Held to the end. The Python server didn't check this.
    let _claim = match app.lock_data() {
        Ok(Some(claim)) => Some(claim),
        Ok(None) => return stop("The server is running. Stop it first."),
        Err(_) => None,
    };
    let there: Vec<String> = [db.clone(), app.objects_dir(), app.manifests_dir(), data.join("secret_key.bin")]
        .iter()
        .filter(|p| p.exists())
        .map(|p| p.file_name().unwrap_or_default().to_string_lossy().into_owned())
        .collect();
    if !there.is_empty() && !force {
        return stop(format!("DATA_DIR is not empty (has {}); pass --force to overwrite", there.join(", ")));
    }
    // The database first. If this is cut off, missing files are uploaded again,
    // but without a database nothing would work.
    println!("restoring DB → {}", db.display());
    for side in ["shared_world.sqlite-wal", "shared_world.sqlite-shm"] {
        let side: PathBuf = data.join(side);
        if side.exists() {
            fs::remove_file(side)?;
        }
    }
    fs::copy(source.join("shared_world.sqlite"), &db)?;
    for (folder, target) in [("objects", app.objects_dir()), ("manifests", app.manifests_dir())] {
        println!("restoring {folder}/ …");
        replace_folder(&source.join(folder), &target)?;
    }
    let key = source.join("secret_key.bin");
    if key.exists() {
        fs::copy(key, data.join("secret_key.bin"))?;
    }
    println!(
        "restore complete from snapshot taken at {}.",
        util::local_time(about["created_at"].as_i64().unwrap_or(0))
    );
    println!("The next server start checks that every file is there and whole.");
    Ok(())
}
