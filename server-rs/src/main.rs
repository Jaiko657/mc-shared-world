//! The Shared World sync server.
//!
//! A rewrite of `server/sync_server.py` with the same API, data folder and
//! commands, for machines where Python needs too much memory and power.

mod admin;
mod cli;
mod config;
mod db;
mod gc;
mod http;
mod index;
mod manifest;
mod pages;
mod perf;
mod recovery;
mod routes;
mod store;
mod util;
mod worlds;

use std::fmt;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError, Weak};

/// The Python server's version, whose behaviour this one has.
pub const VERSION: &str = env!("SHARED_WORLD_VERSION");

/// Everything that the requests share.
pub struct App {
    pub cfg: config::Config,
    me: Weak<App>,
    pool: db::Pool,
    pub index: Mutex<index::Index>,
    /// Held while cleanup deletes a batch, and while a manifest is checked and
    /// recorded, so that cleanup can't remove an object between those two.
    pub store_lock: Mutex<()>,
    /// A large manifest takes several times its size in memory, so they are
    /// handled one at a time.
    pub manifest_work: Mutex<()>,
    gc_running: Mutex<()>,
    pub gc_status: Mutex<gc::Status>,
    pub invite_failures: Mutex<worlds::Failures>,
    pub perf: perf::Perf,
    secret: std::sync::OnceLock<Vec<u8>>,
}

impl App {
    pub fn new(cfg: config::Config) -> Arc<App> {
        Arc::new_cyclic(|me| App {
            cfg,
            me: me.clone(),
            pool: Default::default(),
            index: Default::default(),
            store_lock: Default::default(),
            manifest_work: Default::default(),
            gc_running: Default::default(),
            gc_status: Mutex::new(gc::Status { state: "idle", ..Default::default() }),
            invite_failures: Default::default(),
            perf: perf::Perf::new(),
            secret: Default::default(),
        })
    }

    pub fn db_path(&self) -> PathBuf {
        self.cfg.data.join("shared_world.sqlite")
    }
    pub fn objects_dir(&self) -> PathBuf {
        self.cfg.data.join("objects")
    }
    pub fn manifests_dir(&self) -> PathBuf {
        self.cfg.data.join("manifests")
    }
}

/// Takes a lock. What it protects stays valid if a thread panicked with it.
pub fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

pub type Result<T> = std::result::Result<T, Fail>;

/// Why a request ends early.
pub enum Fail {
    /// A refusal, with a message for the client.
    Http(u16, String),
    /// Not an error: the answer is ready, and nothing should be saved.
    Done(Box<http::Resp>),
    Db(rusqlite::Error),
    Io(std::io::Error),
    /// A stored manifest's file is missing, damaged, or can't be read.
    Unreadable(String),
    Page(minijinja::Error),
}

pub fn abort<T>(status: u16, message: impl Into<String>) -> Result<T> {
    Err(Fail::Http(status, message.into()))
}

impl From<rusqlite::Error> for Fail {
    fn from(e: rusqlite::Error) -> Fail {
        Fail::Db(e)
    }
}

impl From<std::io::Error> for Fail {
    fn from(e: std::io::Error) -> Fail {
        Fail::Io(e)
    }
}

impl From<minijinja::Error> for Fail {
    fn from(e: minijinja::Error) -> Fail {
        Fail::Page(e)
    }
}

impl fmt::Display for Fail {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Fail::Http(status, message) => write!(f, "{status}: {message}"),
            Fail::Done(resp) => write!(f, "answered with {}", resp.status),
            Fail::Db(e) => write!(f, "{e}"),
            Fail::Io(e) => write!(f, "{e}"),
            Fail::Unreadable(message) => f.write_str(message),
            Fail::Page(e) => write!(f, "{e:#}"),
        }
    }
}

impl Fail {
    pub fn is_disk_full(&self, app: &App) -> bool {
        match self {
            Fail::Io(e) => matches!(e.kind(), std::io::ErrorKind::StorageFull | std::io::ErrorKind::QuotaExceeded),
            Fail::Db(e) => match e.sqlite_error_code() {
                Some(rusqlite::ErrorCode::DiskFull) => true,
                // Depending on which file couldn't grow, SQLite may only say
                // that reading or writing failed.
                Some(rusqlite::ErrorCode::SystemIoFailure) => {
                    free_space(&app.cfg.data).is_some_and(|free| free < 1024 * 1024)
                }
                _ => false,
            },
            _ => false,
        }
    }
}

#[cfg(unix)]
#[allow(clippy::unnecessary_cast)] // the types differ between machines
fn free_space(path: &std::path::Path) -> Option<u64> {
    use std::os::unix::ffi::OsStrExt;
    let path = std::ffi::CString::new(path.as_os_str().as_bytes()).ok()?;
    // SAFETY: the path ends in a zero byte, and statvfs fills in the struct.
    unsafe {
        let mut stats: libc::statvfs = std::mem::zeroed();
        (libc::statvfs(path.as_ptr(), &mut stats) == 0).then(|| stats.f_bavail as u64 * stats.f_frsize as u64)
    }
}

#[cfg(not(unix))]
fn free_space(_: &std::path::Path) -> Option<u64> {
    None
}

fn main() -> std::process::ExitCode {
    cli::main()
}
