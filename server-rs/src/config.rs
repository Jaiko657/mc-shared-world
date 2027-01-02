//! Settings, from the same environment variables as the Python server.

use std::env;
use std::path::PathBuf;

const SMALL_MEMORY_BYTES: u64 = 700 * 1024 * 1024;

pub struct Config {
    pub data: PathBuf,
    pub max_object_bytes: u64,
    pub retain_versions: i64,
    pub auto_gc: bool,
    pub gc_safety_seconds: i64,
    pub profile: String,
    pub reason: String,
    /// Requests handled at once. A thread only exists while it is needed, and a
    /// slow upload occupies one without using the processor.
    pub threads: usize,
    pub parallel_transfers: i64,
    pub safe_writes: bool,
}

fn setting(name: &str) -> Option<String> {
    env::var(name).ok().map(|v| v.trim().to_owned()).filter(|v| !v.is_empty())
}

fn int(name: &str, default: i64, low: i64, high: i64) -> Result<i64, String> {
    let Some(raw) = setting(name) else { return Ok(default) };
    match raw.parse() {
        Ok(n) if (low..=high).contains(&n) => Ok(n),
        _ if high == i64::MAX => Err(format!("{name} must be a whole number from {low} up, not '{raw}'")),
        _ => Err(format!("{name} must be a whole number from {low} to {high}, not '{raw}'")),
    }
}

#[cfg(unix)]
pub fn machine() -> String {
    // SAFETY: uname fills in the struct, and its strings end in a zero byte.
    unsafe {
        let mut name: libc::utsname = std::mem::zeroed();
        if libc::uname(&mut name) != 0 {
            return String::new();
        }
        std::ffi::CStr::from_ptr(name.machine.as_ptr()).to_string_lossy().into_owned()
    }
}

#[cfg(unix)]
pub fn memory_bytes() -> Option<u64> {
    // SAFETY: sysconf only returns a number.
    let (pages, size) = unsafe { (libc::sysconf(libc::_SC_PHYS_PAGES), libc::sysconf(libc::_SC_PAGE_SIZE)) };
    (pages > 0 && size > 0).then(|| pages as u64 * size as u64)
}

#[cfg(not(unix))]
pub fn machine() -> String {
    env::consts::ARCH.to_owned()
}

#[cfg(not(unix))]
pub fn memory_bytes() -> Option<u64> {
    None
}

fn detect() -> (&'static str, String) {
    if machine().starts_with("armv6") {
        return ("small", "this is a Pi Zero W or first-generation Pi".into());
    }
    match memory_bytes() {
        Some(bytes) if bytes < SMALL_MEMORY_BYTES => {
            ("small", format!("this machine has {} MB of memory", bytes / 1024 / 1024))
        }
        _ => ("standard", "this machine is faster than a Pi Zero W".into()),
    }
}

impl Config {
    pub fn load() -> Result<Config, String> {
        let wanted = setting("SHARED_WORLD_PROFILE").unwrap_or_default().to_lowercase();
        let (profile, reason) = match wanted.as_str() {
            "" | "auto" => detect(),
            "small" => ("small", "set by SHARED_WORLD_PROFILE".into()),
            "standard" => ("standard", "set by SHARED_WORLD_PROFILE".into()),
            other => return Err(format!("SHARED_WORLD_PROFILE must be auto, small or standard, not '{other}'")),
        };
        let (threads, parallel, safe) = if profile == "small" { (16, 1, 0) } else { (32, 4, 1) };
        let data = PathBuf::from(setting("SHARED_WORLD_DATA").unwrap_or_else(|| "./dev-data".into()));
        Ok(Config {
            data: std::path::absolute(&data).unwrap_or(data),
            max_object_bytes: int("SHARED_WORLD_MAX_OBJECT_BYTES", 64 * 1024 * 1024, 0, i64::MAX)? as u64,
            retain_versions: int("SHARED_WORLD_RETAIN_VERSIONS", 50, 0, i64::MAX)?,
            auto_gc: int("SHARED_WORLD_AUTO_GC", 1, 0, i64::MAX)? != 0,
            gc_safety_seconds: int("SHARED_WORLD_GC_SAFETY_SECONDS", 6 * 3600, 0, i64::MAX)?,
            profile: profile.into(),
            reason,
            threads: int("SHARED_WORLD_THREADS", threads, 1, 64)? as usize,
            parallel_transfers: int("SHARED_WORLD_PARALLEL_TRANSFERS", parallel, 1, 16)?,
            safe_writes: int("SHARED_WORLD_SAFE_WRITES", safe, 0, 1)? == 1,
        })
    }
}
