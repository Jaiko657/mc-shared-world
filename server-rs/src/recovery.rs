//! What happens before the first request: repairs after a crash or power cut.

use std::fs::{self, File, TryLockError};
use std::io;
use std::path::Path;
use std::time::Duration;

use crate::util::{self, Hash};
use crate::worlds::{NO_LEASE, NO_RECOVERY};
use crate::{App, Result, db, log};

impl App {
    pub fn ensure_storage(&self) -> io::Result<()> {
        for folder in [self.cfg.data.clone(), self.objects_dir(), self.manifests_dir()] {
            fs::create_dir_all(folder)?;
        }
        Ok(())
    }

    /// Claims the data folder for this process, or returns None if another has
    /// it. The lock ends with the process. The Python server takes the same one.
    ///
    /// The server remembers which objects are stored, and cleanup relies on
    /// locks inside the process, so nothing else may delete while it runs.
    pub fn lock_data(&self) -> io::Result<Option<File>> {
        let file = File::options().create(true).append(true).open(self.cfg.data.join("server.lock"))?;
        match file.try_lock() {
            Ok(()) => Ok(Some(file)),
            Err(TryLockError::WouldBlock) => Ok(None),
            Err(TryLockError::Error(e)) => Err(e),
        }
    }

    /// Creates or upgrades the database and repairs what a crash left behind.
    /// Keep what it returns for as long as the server runs.
    pub fn prepare(&self) -> Result<Option<File>> {
        self.ensure_storage()?;
        let mut waiting = false;
        let claim = loop {
            match self.lock_data() {
                Ok(Some(file)) => break Some(file),
                Ok(None) if !waiting => {
                    waiting = true;
                    let data = self.cfg.data.display();
                    log!("WARNING", "{data} is in use by another server or a cleanup; waiting for it to finish");
                }
                Ok(None) => {}
                Err(e) => {
                    // Some network drives have no file locks. Don't refuse to start.
                    let data = self.cfg.data.display();
                    log!("WARNING", "could not lock {data}: {e}. Don't run gc-objects while the server is up.");
                    break None;
                }
            }
            std::thread::sleep(Duration::from_secs(1));
        };
        db::init(self)?;
        run(self)?;
        if db::exists(&*self.db()?, "SELECT 1 FROM users", ())? {
            log!("INFO", "Bearer auth enabled (users table populated).");
        } else {
            log!(
                "WARNING",
                "No users registered — running in unauthenticated dev mode. \
                 Run `shared-world-server create-user <id>` to enable bearer auth."
            );
        }
        Ok(claim)
    }
}

/// No world's current version changes here: a save either finished or it didn't.
pub fn run(app: &App) -> Result<()> {
    let db = app.db()?;
    let now = util::now();
    // UPLOADING and COMMITTING are states of old versions. Whoever was saving
    // keeps their lease, or the first go at their unsaved changes.
    let stuck = db::rows(&db, "SELECT world_id, state FROM worlds WHERE state IN ('UPLOADING', 'COMMITTING')", ())?;
    for world in &stuck {
        log!("INFO", "recovering world {}: was {}", world["world_id"], world["state"]);
    }
    if !stuck.is_empty() {
        db::write(&db, || {
            for sql in [
                format!(
                    "UPDATE worlds SET state = 'DIRTY', recovery_owner_account = lease_owner_account, \
                            recovery_owner_display = lease_owner_display_name, recovery_started_at = ?1, \
                            dirty_expires_at = CASE WHEN dirty_max_seconds > 0 THEN ?1 + dirty_max_seconds END, \
                            {NO_LEASE}, updated_at = ?1 \
                      WHERE state = 'UPLOADING' AND COALESCE(lease_expires_at, 0) < ?1"
                ),
                format!(
                    "UPDATE worlds SET state = 'AVAILABLE', {NO_LEASE}, {NO_RECOVERY}, updated_at = ?1 \
                      WHERE state = 'COMMITTING' AND COALESCE(lease_expires_at, 0) < ?1"
                ),
                "UPDATE worlds SET state = 'LEASED', updated_at = ?1 WHERE state IN ('UPLOADING', 'COMMITTING')".into(),
            ] {
                db::run(&db, &sql, [now])?;
            }
            Ok(())
        })?;
    }

    // Forget objects whose file is missing, or cut short by a power cut, so that
    // the next upload that needs one sends it again.
    let mut damaged = Vec::new();
    {
        let mut statement = db.prepare("SELECT sha256, size_bytes FROM storage_objects")?;
        let mut rows = statement.query([])?;
        while let Some(row) = rows.next()? {
            let (name, size): (String, i64) = (row.get(0)?, row.get(1)?);
            let there = match Hash::parse(&name).map(|hash| fs::metadata(app.object_path(&hash))) {
                Some(Ok(file)) => file.len() as i64 == size,
                Some(Err(e)) if e.kind() != io::ErrorKind::NotFound => return Err(e.into()),
                _ => false,
            };
            if !there {
                damaged.push(name);
            }
        }
    }
    if !damaged.is_empty() {
        log!("WARNING", "{} stored object(s) are missing or damaged; they will be uploaded again", damaged.len());
        db::write(&db, || {
            for name in &damaged {
                db::run(&db, "DELETE FROM storage_objects WHERE sha256 = ?", [name])?;
            }
            Ok(())
        })?;
    }

    // Uploads that were cut off.
    for root in [app.objects_dir(), app.manifests_dir()] {
        each_file(&root, &mut |path| {
            if is_unfinished(path) && fs::remove_file(path).is_ok() {
                log!("INFO", "removed unfinished file {}", path.display());
            }
        })?;
    }
    app.load_index()?;
    if app.cfg.auto_gc {
        app.clean_up_with_shares("startup");
    }
    Ok(())
}

pub fn is_unfinished(path: &Path) -> bool {
    path.file_name().is_some_and(|name| name.to_string_lossy().contains(".tmp."))
}

/// Calls `each` for every file in a folder and the folders in it.
pub fn each_file(root: &Path, each: &mut dyn FnMut(&Path)) -> io::Result<()> {
    for entry in fs::read_dir(root)? {
        let entry = entry?;
        if entry.file_type()?.is_dir() {
            each_file(&entry.path(), each)?;
        } else {
            each(&entry.path());
        }
    }
    Ok(())
}
