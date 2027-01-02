//! Objects (the contents of files and chunks) and manifests, stored under the
//! sha256 of what they hold.
//!
//! An upload asks which objects are missing, sends those, then the manifest or
//! what changed in it, and then commits. A download fetches the manifest and
//! then the objects it lacks.

use std::fs::{self, File};
use std::io::{self, BufRead, Read, Write};
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use serde_json::json;

use crate::http::{Body, NOT_FOUND, Req, Resp};
use crate::manifest::{Changes, Manifest};
use crate::perf::span;
use crate::util::{self, Hash, Hasher};
use crate::{App, Fail, Result, abort, db, lock, log};

const MAX_MANIFEST_SENT: u64 = 16 * 1024 * 1024;
const MAX_MANIFEST: u64 = 64 * 1024 * 1024;

impl App {
    pub fn object_path(&self, hash: &Hash) -> PathBuf {
        let name = hash.to_string();
        self.objects_dir().join(&name[..2]).join(name)
    }

    pub fn manifest_path(&self, hash: &Hash) -> PathBuf {
        let name = hash.to_string();
        self.manifests_dir().join(&name[..2]).join(name + ".json")
    }
}

fn hash_arg(req: &Req) -> Result<Hash> {
    Hash::parse(&req.args[0]).ok_or_else(|| Fail::Http(400, "invalid hash".into()))
}

/// A file that is still being written. Dropping it deletes it.
struct Unfinished {
    file: Option<File>,
    path: PathBuf,
}

impl Unfinished {
    fn create(dest: &Path) -> io::Result<Unfinished> {
        let mut name = dest.file_name().unwrap_or_default().to_owned();
        name.push(format!(".tmp.{}", util::hex(&util::random_bytes::<6>())));
        let path = dest.with_file_name(name);
        let file = match File::create(&path) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                fs::create_dir_all(path.parent().unwrap())?;
                File::create(&path)?
            }
            other => other?,
        };
        Ok(Unfinished { file: Some(file), path })
    }

    fn write_all(&mut self, bytes: &[u8]) -> io::Result<()> {
        self.file.as_mut().unwrap().write_all(bytes)
    }

    /// Moves the complete file into place.
    fn publish(mut self, app: &App, dest: &Path) -> io::Result<()> {
        let file = self.file.take().unwrap();
        if app.cfg.safe_writes && !cfg!(unix) {
            // There is no flush for everything at once to do in store_manifest.
            file.sync_all()?;
        }
        drop(file);
        match fs::rename(&self.path, dest) {
            // Windows refuses to replace a file that another request is
            // reading. The same hash means the same bytes, so that one is fine.
            Err(e) if e.kind() == io::ErrorKind::PermissionDenied && dest.exists() => {}
            Err(e) => return Err(e),
            Ok(()) => self.path.clear(),
        }
        Ok(())
    }
}

impl Drop for Unfinished {
    fn drop(&mut self) {
        self.file = None;
        if !self.path.as_os_str().is_empty() {
            let _ = fs::remove_file(&self.path);
        }
    }
}

/// Waits until everything written so far is on the disk.
fn flush_disk() {
    #[cfg(unix)]
    // SAFETY: takes nothing and returns nothing.
    unsafe {
        libc::sync()
    }
}

// ----------------------------------------------------------------- objects --

#[derive(Deserialize)]
struct Hashes {
    #[serde(default)]
    hashes: Option<Vec<Hash>>,
}

fn read_hashes(req: &mut Req, most: usize) -> Result<Vec<Hash>> {
    let raw = req.body.read_all(16 * 1024 * 1024)?;
    let wanted: Option<Hashes> =
        serde_json::from_slice(&raw).map_err(|e| Fail::Http(400, format!("hashes not valid: {e}")))?;
    let hashes = wanted.and_then(|w| w.hashes).unwrap_or_default();
    if hashes.len() > most {
        return abort(413, format!("too many hashes in one batch (max {most})"));
    }
    Ok(hashes)
}

/// Which of these objects does the server not have?
pub fn missing(app: &App, req: &mut Req) -> Result<Resp> {
    let hashes = read_hashes(req, 100_000)?;
    let index = lock(&app.index);
    let missing: Vec<String> = hashes.iter().filter(|h| index.stored(h).is_none()).map(Hash::to_string).collect();
    drop(index);
    Ok(Resp::json(&json!({ "missing": missing })))
}

/// True if the object is stored and its file is there. Someone may have deleted
/// files by hand, or restored a backup without them.
fn have(app: &App, hash: &Hash) -> bool {
    let stored = lock(&app.index).stored(hash).is_some();
    if stored && !app.object_path(hash).exists() {
        log!("WARNING", "the file of object {hash} is gone; accepting it again");
        return false;
    }
    stored
}

pub fn put_object(app: &App, req: &mut Req) -> Result<Resp> {
    let hash = hash_arg(req)?;
    if have(app, &hash) {
        req.body.drain();
        let size = lock(&app.index).stored(&hash);
        return Ok(Resp::json(&json!({"ok": true, "stored": false, "size_bytes": size})));
    }
    let dest = app.object_path(&hash);
    let mut file = Unfinished::create(&dest)?;
    let mut hasher = Hasher::new();
    let mut size = 0;
    span("object.stream_write", || -> Result<()> {
        loop {
            let piece = req.body.fill_buf()?;
            let n = piece.len();
            if n == 0 {
                return Ok(());
            }
            size += n as u64;
            if size > app.cfg.max_object_bytes {
                let limit = app.cfg.max_object_bytes / (1024 * 1024);
                return abort(413, format!("this server accepts files up to {limit} MB"));
            }
            hasher.update(piece);
            file.write_all(piece)?;
            req.body.consume(n);
        }
    })?;
    let actual = hasher.finish().to_string();
    if actual != req.args[0] {
        return abort(409, format!("hash mismatch: body is {}…, url says {}…", &actual[..16], &req.args[0][..16]));
    }
    file.publish(app, &dest)?;
    if let Err(e) = record(app, &[(hash, size)]) {
        if e.is_disk_full(app) {
            let _ = fs::remove_file(&dest);
        }
        return Err(e);
    }
    Ok(Resp::json(&json!({"ok": true, "stored": true, "size_bytes": size})))
}

/// Notes objects whose files are in place. One transaction, so one disk flush.
fn record(app: &App, objects: &[(Hash, u64)]) -> Result<()> {
    if objects.is_empty() {
        return Ok(());
    }
    let db = app.db()?;
    db::write(&db, || {
        let mut insert = db.prepare_cached(
            "INSERT INTO storage_objects (sha256, size_bytes, ref_count, path, created_at) VALUES (?, ?, 0, ?, ?) \
             ON CONFLICT(sha256) DO UPDATE SET created_at = excluded.created_at, size_bytes = excluded.size_bytes",
        )?;
        let now = util::now();
        for (hash, size) in objects {
            let name = hash.to_string();
            insert.execute((&name, *size as i64, format!("objects/{}/{name}", &name[..2]), now))?;
        }
        Ok(())
    })?;
    let mut index = lock(&app.index);
    for (hash, size) in objects {
        index.add(*hash, *size);
    }
    Ok(())
}

#[derive(Serialize)]
struct Received {
    hash: String,
    stored: bool,
    size_bytes: u64,
}

/// Many objects in one request: for each, its 32-byte hash, its length as 8
/// bytes with the highest first, and its contents.
pub fn put_batch(app: &App, req: &mut Req) -> Result<Resp> {
    let mut new = Vec::new();
    let mut results = Vec::new();
    let read = span("batch.read_and_store", || read_batch(app, &mut req.body, &mut new, &mut results));
    // Also if it failed: cleanup only finds objects that are recorded.
    let recorded = span("batch.db_commit", || record(app, &new));
    read?;
    recorded?;
    Ok(Resp::json(&json!({"results": results, "bytes_received": req.body.received})))
}

fn cut_off(what: &str) -> Fail {
    Fail::Http(400, format!("truncated batch frame {what}"))
}

fn read_batch(app: &App, body: &mut Body, new: &mut Vec<(Hash, u64)>, results: &mut Vec<Received>) -> Result<()> {
    let mut seen = std::collections::HashSet::new();
    while !body.fill_buf()?.is_empty() {
        let mut header = [0; 40];
        body.read_exact(&mut header).map_err(|e| match e.kind() {
            io::ErrorKind::UnexpectedEof => cut_off("header"),
            _ => e.into(),
        })?;
        let hash = Hash(header[..32].try_into().unwrap());
        let length = u64::from_be_bytes(header[32..].try_into().unwrap());
        if length > app.cfg.max_object_bytes {
            return abort(400, format!("frame for {}… exceeds MAX_OBJECT_BYTES", &hash.to_string()[..8]));
        }
        let wanted = !seen.contains(&hash) && !have(app, &hash);
        let dest = app.object_path(&hash);
        let mut file = if wanted { Some((Unfinished::create(&dest)?, Hasher::new())) } else { None };
        let mut left = length;
        while left > 0 {
            let piece = body.fill_buf()?;
            let n = piece.len().min(left as usize);
            if n == 0 {
                return Err(cut_off("body"));
            }
            if let Some((file, hasher)) = &mut file {
                hasher.update(&piece[..n]);
                file.write_all(&piece[..n])?;
            }
            body.consume(n);
            left -= n as u64;
        }
        if let Some((file, hasher)) = file {
            let (actual, hash) = (hasher.finish(), hash);
            if actual != hash {
                let (actual, hash) = (actual.to_string(), hash.to_string());
                return abort(
                    409,
                    format!("hash mismatch in batch frame: body is {}…, header says {}…", &actual[..16], &hash[..16]),
                );
            }
            file.publish(app, &dest)?;
            new.push((hash, length));
            seen.insert(hash);
        }
        results.push(Received { hash: hash.to_string(), stored: wanted, size_bytes: length });
    }
    Ok(())
}

fn send_file(path: &Path, kind: &str) -> Result<Resp> {
    let file = match File::open(path) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => return abort(404, NOT_FOUND),
        other => other?,
    };
    let length = file.metadata()?.len();
    Ok(Resp::stream(kind, Some(length), move |out| copy(file, length, out)).with("cache-control", "no-cache"))
}

/// Sends exactly as much as was promised.
fn copy(file: File, length: u64, out: &mut impl Write) -> io::Result<()> {
    if io::copy(&mut file.take(length), out)? != length {
        return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "a stored file got shorter"));
    }
    Ok(())
}

pub fn get_object(app: &App, req: &mut Req) -> Result<Resp> {
    send_file(&app.object_path(&hash_arg(req)?), "application/octet-stream")
}

/// Many objects in one response, in the shape of [`put_batch`]. One that isn't
/// there has length 0, and the client then asks for it on its own.
pub fn fetch_batch(app: &App, req: &mut Req) -> Result<Resp> {
    let hashes = read_hashes(req, 1000)?;
    let paths: Vec<(Hash, PathBuf)> = hashes.into_iter().map(|h| (h, app.object_path(&h))).collect();
    Ok(Resp::stream("application/octet-stream", None, move |out| {
        for (hash, path) in paths {
            let file = match File::open(&path) {
                Ok(file) => Some(file),
                Err(e) => {
                    if e.kind() != io::ErrorKind::NotFound {
                        log!("WARNING", "could not read {}: {e}", path.display());
                    }
                    None
                }
            };
            let length = file.as_ref().map_or(Ok(0), |f| f.metadata().map(|m| m.len()))?;
            out.write_all(&hash.0)?;
            out.write_all(&length.to_be_bytes())?;
            if let Some(file) = file {
                copy(file, length, out)?;
            }
        }
        Ok(())
    }))
}

// --------------------------------------------------------------- manifests --

/// The request body, unzipped if the client zipped it.
fn read_manifest_body(req: &mut Req) -> Result<Vec<u8>> {
    let zipped = req.header("content-encoding").is_some_and(|e| e.eq_ignore_ascii_case("gzip"));
    let raw = req.body.read_all(MAX_MANIFEST_SENT)?;
    if raw.is_empty() {
        return abort(400, "empty body");
    }
    if !zipped {
        return Ok(raw);
    }
    let mut out = Vec::new();
    flate2::read::MultiGzDecoder::new(&raw[..])
        .take(MAX_MANIFEST + 1)
        .read_to_end(&mut out)
        .map_err(|e| Fail::Http(400, format!("gzip decode failed: {e}")))?;
    if out.len() as u64 > MAX_MANIFEST {
        return abort(413, "manifest too large after gzip decode");
    }
    Ok(out)
}

pub fn post_manifest(app: &App, req: &mut Req) -> Result<Resp> {
    let raw = read_manifest_body(req)?;
    let _one_at_a_time = lock(&app.manifest_work);
    store_manifest(app, &raw)
}

/// Stores a manifest from how it differs from one that is already stored. The
/// result must have the promised hash, so it is exactly what the client would
/// have sent in full. On any refusal the client does send it in full.
pub fn post_manifest_changes(app: &App, req: &mut Req) -> Result<Resp> {
    let invalid = |e| Fail::Http(400, format!("changes not valid: {e}"));
    let body = read_manifest_body(req)?;
    let _one_at_a_time = lock(&app.manifest_work);
    let changes = Changes::parse(&body).map_err(invalid)?;
    let Ok(base) = fs::read(app.manifest_path(&changes.base)) else {
        return abort(409, "the base manifest is not stored");
    };
    if Hash::of(&base) != changes.base {
        return abort(409, "the base manifest is damaged");
    }
    let raw = span("manifest.apply_changes", || changes.apply(&base)).map_err(invalid)?;
    if Hash::of(&raw) != changes.hash {
        return abort(409, "the changes don't give the promised manifest");
    }
    drop(base);
    store_manifest(app, &raw)
}

fn check_stored(app: &App, objects: &[Hash]) -> Result<()> {
    let index = lock(&app.index);
    let mut missing = objects.iter().filter(|h| index.stored(h).is_none());
    if let Some(first) = missing.next() {
        let count = 1 + missing.count();
        return abort(
            409,
            format!("manifest references {count} missing object(s), first: {}…", &first.to_string()[..16]),
        );
    }
    Ok(())
}

fn store_manifest(app: &App, raw: &[u8]) -> Result<Resp> {
    let hash = Hash::of(raw);
    let name = hash.to_string();
    let answer =
        |size: i64, entries: i64| Resp::json(&json!({"hash": name, "total_size_bytes": size, "entry_count": entries}));
    let db = app.db()?;

    // It may be stored already, such as when the client didn't get the answer.
    {
        let _no_cleanup = lock(&app.store_lock);
        if let Some(known) = db::row(&db, "SELECT size_bytes, entry_count FROM manifests WHERE hash = ?", [&name])? {
            match app.index_manifest(&hash) {
                Ok(()) => {
                    {
                        let index = lock(&app.index);
                        let ids = index.manifest(&hash).unwrap_or_default();
                        let missing = ids.iter().filter(|&&id| index.size(id).is_none()).count();
                        if missing > 0 {
                            return abort(409, format!("manifest references {missing} missing object(s)"));
                        }
                    }
                    // The client is about to commit this, so cleanup has to
                    // leave it alone for a while again.
                    db::run(&db, "UPDATE manifests SET created_at = ? WHERE hash = ?", (util::now(), &name))?;
                    return Ok(answer(
                        db::number(&known, "size_bytes").unwrap_or(0),
                        db::number(&known, "entry_count").unwrap_or(0),
                    ));
                }
                Err(e) => log!("WARNING", "{e}; storing it again"),
            }
        }
    }

    let manifest = span("manifest.validate", || Manifest::check(raw)).map_err(|e| Fail::Http(400, e))?;
    check_stored(app, &manifest.objects)?;

    // Write it even if the file exists: a power cut during an earlier attempt
    // can leave it empty.
    let path = app.manifest_path(&hash);
    span("manifest.write_file", || {
        let mut file = Unfinished::create(&path)?;
        file.write_all(raw)?;
        file.publish(app, &path)
    })?;
    if app.cfg.safe_writes {
        // One flush covers this manifest and every object uploaded for it, so a
        // power cut can't leave a confirmed save pointing at empty files.
        span("manifest.disk_sync", flush_disk);
    }
    let entries = manifest.entry_count as i64;
    span("manifest.db_insert", || {
        let _no_cleanup = lock(&app.store_lock);
        // Check again now that cleanup can't run in between.
        check_stored(app, &manifest.objects)?;
        if !path.exists() {
            return abort(409, "manifest was cleaned up while it was being stored");
        }
        db::run(
            &db,
            "INSERT INTO manifests (hash, size_bytes, entry_count, created_at) VALUES (?, ?, ?, ?) \
             ON CONFLICT(hash) DO UPDATE SET created_at = excluded.created_at",
            (&name, manifest.total_size, entries, util::now()),
        )?;
        lock(&app.index).add_manifest(hash, &manifest.objects);
        Ok(())
    })?;
    Ok(answer(manifest.total_size, entries))
}

pub fn get_manifest(app: &App, req: &mut Req) -> Result<Resp> {
    send_file(&app.manifest_path(&hash_arg(req)?), "application/json")
}
