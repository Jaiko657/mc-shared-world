//! Cleanup: deletes objects and manifests that nothing needs any more.

use std::collections::HashSet;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::TryLockError;
use std::time::{Duration, Instant};

use rusqlite::Connection;
use serde::Serialize;
use serde_json::{Value, json};

use crate::index::IdSet;
use crate::util::{self, Hash};
use crate::{App, Result, db, lock, log, worlds};

/// Files deleted per transaction. Larger batches mean fewer disk flushes, but
/// other requests wait longer to write.
const BATCH: usize = 1000;
/// Between batches, so that a waiting save gets its turn.
const PAUSE: Duration = Duration::from_millis(25);

#[derive(Clone, Default, Serialize)]
pub struct Status {
    pub state: &'static str,
    pub phase: Option<&'static str>,
    pub total: usize,
    pub done: usize,
    pub removed_manifests: usize,
    pub removed_objects: usize,
    pub freed_bytes: u64,
    pub started_at: Option<i64>,
    pub finished_at: Option<i64>,
    pub error: Option<String>,
}

#[derive(Clone, Copy, Default, Serialize)]
pub struct Removed {
    pub removed_manifests: usize,
    pub removed_objects: usize,
    pub freed_manifest_bytes: u64,
    pub freed_object_bytes: u64,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub skipped: bool,
}

/// Published versions, autosaves, and anything recent enough to belong to an
/// upload that is still going.
fn live_manifests(db: &Connection, cutoff: i64) -> Result<HashSet<Hash>> {
    let mut statement = db.prepare_cached(
        "SELECT manifest_hash FROM world_versions \
         UNION SELECT checkpoint_manifest_hash FROM worlds WHERE checkpoint_manifest_hash IS NOT NULL \
         UNION SELECT hash FROM manifests WHERE created_at >= ?",
    )?;
    let mut rows = statement.query([cutoff])?;
    let mut out = HashSet::new();
    while let Some(row) = rows.next()? {
        out.extend(Hash::parse(row.get_ref(0)?.as_str().unwrap_or("")));
    }
    Ok(out)
}

/// The older rows of a table that aren't live.
fn dead(db: &Connection, sql: &str, cutoff: i64, live: impl Fn(&Hash) -> bool) -> Result<Vec<Hash>> {
    let mut statement = db.prepare(sql)?;
    let mut rows = statement.query([cutoff])?;
    let mut out = Vec::new();
    while let Some(row) = rows.next()? {
        out.extend(Hash::parse(row.get_ref(0)?.as_str().unwrap_or("")).filter(|h| !live(h)));
    }
    Ok(out)
}

struct Sweep<'a> {
    app: &'a App,
    db: &'a Connection,
    cutoff: i64,
}

impl Sweep<'_> {
    /// Deletes `dead` in batches, skipping what came back into use since.
    fn run(
        &self,
        dead: &[Hash],
        path: impl Fn(&Hash) -> PathBuf,
        delete: &str,
        back_in_use: impl Fn() -> Result<HashSet<Hash>>,
        forget: impl Fn(&Hash),
        count: impl Fn(&mut Status, usize),
    ) -> Result<(usize, u64)> {
        let (mut removed_total, mut freed_total) = (0, 0);
        for batch in dead.chunks(BATCH) {
            let mut removed = Vec::new();
            let mut freed = 0;
            {
                let _nothing_is_stored_meanwhile = lock(&self.app.store_lock);
                let result = db::write(self.db, || {
                    let spared = back_in_use()?;
                    for hash in batch {
                        if spared.contains(hash) || db::run(self.db, delete, (hash.to_string(), self.cutoff))? != 1 {
                            continue;
                        }
                        let path = path(hash);
                        match remove(&path) {
                            Ok(size) => freed += size,
                            Err(e) => log!("WARNING", "gc: could not remove {}: {e}", path.display()),
                        }
                        removed.push(*hash);
                    }
                    Ok(())
                });
                // Also if it was undone: files may be gone already, and
                // forgetting an object only costs a repeated upload.
                removed.iter().for_each(&forget);
                result?;
            }
            removed_total += removed.len();
            freed_total += freed;
            let mut status = lock(&self.app.gc_status);
            status.done += batch.len();
            status.freed_bytes += freed;
            count(&mut status, removed.len());
            drop(status);
            std::thread::sleep(PAUSE);
        }
        Ok((removed_total, freed_total))
    }
}

/// Deletes a file. Returns its size, or 0 if it was gone already.
fn remove(path: &Path) -> io::Result<u64> {
    match path.metadata().and_then(|m| std::fs::remove_file(path).map(|()| m.len())) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(0),
        other => other,
    }
}

impl App {
    /// Deletes everything that no version, autosave or recent upload needs.
    ///
    /// Anything newer than `safety` seconds stays, needed or not, since it may
    /// belong to an upload that hasn't been saved yet. Fails before deleting
    /// anything that could be in use if a manifest can't be read: there is no
    /// telling which objects it needs. Only one runs at a time.
    pub fn clean_up(&self, safety: i64) -> Result<Removed> {
        let _running = match self.gc_running.try_lock() {
            Ok(guard) => guard,
            Err(TryLockError::Poisoned(guard)) => guard.into_inner(),
            Err(TryLockError::WouldBlock) => return Ok(Removed { skipped: true, ..Removed::default() }),
        };
        *lock(&self.gc_status) =
            Status { state: "running", phase: Some("mark"), started_at: Some(util::now()), ..Status::default() };
        let result = self.clean_up_now(util::now() - safety);
        let mut status = lock(&self.gc_status);
        status.phase = None;
        status.finished_at = Some(util::now());
        match &result {
            Ok(_) => status.state = "done",
            Err(e) => {
                status.state = "error";
                status.error = Some(e.to_string());
            }
        }
        result
    }

    fn clean_up_now(&self, cutoff: i64) -> Result<Removed> {
        let db = self.db()?;
        let live = live_manifests(&db, cutoff)?;
        let dead_manifests =
            dead(&db, "SELECT hash FROM manifests WHERE created_at < ?", cutoff, |h| live.contains(h))?;
        let mut needed = IdSet::default();
        for hash in &live {
            self.index_manifest(hash)?;
            for &id in lock(&self.index).manifest(hash).unwrap_or_default() {
                needed.insert(id);
            }
        }
        let dead_objects = dead(&db, "SELECT sha256 FROM storage_objects WHERE created_at < ?", cutoff, |h| {
            lock(&self.index).lookup(h).is_some_and(|id| needed.contains(id))
        })?;
        drop(needed);

        let phase = |phase| lock(&self.gc_status).phase = Some(phase);
        lock(&self.gc_status).total = dead_manifests.len() + dead_objects.len();
        let newly_live = || -> Result<HashSet<Hash>> { Ok(&live_manifests(&db, cutoff)? - &live) };
        let sweep = Sweep { app: self, db: &db, cutoff };

        phase("sweep_manifests");
        let (removed_manifests, freed_manifest_bytes) = sweep.run(
            &dead_manifests,
            |h| self.manifest_path(h),
            "DELETE FROM manifests WHERE hash = ? AND created_at < ?",
            newly_live,
            |h| lock(&self.index).forget_manifest(h),
            |status, n| status.removed_manifests += n,
        )?;
        phase("sweep_objects");
        let dead_set: HashSet<Hash> = dead_objects.iter().copied().collect();
        let (removed_objects, freed_object_bytes) = sweep.run(
            &dead_objects,
            |h| self.object_path(h),
            "DELETE FROM storage_objects WHERE sha256 = ? AND created_at < ?",
            || {
                let mut ids = IdSet::default();
                let manifests = newly_live()?;
                if manifests.is_empty() {
                    return Ok(HashSet::new());
                }
                for hash in &manifests {
                    self.index_manifest(hash)?;
                }
                let index = lock(&self.index);
                for &id in manifests.iter().flat_map(|h| index.manifest(h).unwrap_or_default()) {
                    ids.insert(id);
                }
                Ok(dead_set.iter().filter(|h| index.lookup(h).is_some_and(|id| ids.contains(id))).copied().collect())
            },
            |h| lock(&self.index).remove(h),
            |status, n| status.removed_objects += n,
        )?;
        lock(&self.index).compact();
        Ok(Removed { removed_manifests, removed_objects, freed_manifest_bytes, freed_object_bytes, skipped: false })
    }

    /// Cleans up on a thread of its own, so that nobody waits for it.
    pub fn clean_up_later(&self, after: String) {
        if !self.cfg.auto_gc {
            return;
        }
        let app = self.me.upgrade().unwrap();
        let started = std::thread::Builder::new()
            .name("auto-gc".into())
            .stack_size(512 * 1024)
            .spawn(move || app.clean_up_with_shares(&after));
        if let Err(e) = started {
            log!("WARNING", "could not start the cleanup: {e}");
        }
    }

    pub fn clean_up_with_shares(&self, after: &str) {
        let start = Instant::now();
        let result = self
            .db()
            .and_then(|db| worlds::delete_abandoned_shares(&db))
            .and_then(|()| self.clean_up(self.cfg.gc_safety_seconds));
        match result {
            Ok(r) if r.removed_objects + r.removed_manifests > 0 => log!(
                "INFO",
                "auto-gc after {after}: -{} objects ({:.2} MiB) -{} manifests in {} ms",
                r.removed_objects,
                r.freed_object_bytes as f64 / 1048576.0,
                r.removed_manifests,
                start.elapsed().as_millis()
            ),
            Ok(_) => {}
            Err(e) => log!("WARNING", "auto-gc after {after} failed: {e}"),
        }
    }
}

/// How much is stored, and how much of that the saved versions need.
pub fn storage_stats(app: &App) -> Result<Value> {
    let db = app.db()?;
    let count: Option<i64> = db::value(&db, "SELECT COUNT(*) FROM manifests", ())?;
    let logical: i64 = db::value(&db, "SELECT SUM(total_size_bytes) FROM world_versions", ())?.unwrap_or(0);
    let (mut seen, mut live_count, mut live_bytes) = (IdSet::default(), 0, 0);
    for row in db::rows(&db, "SELECT DISTINCT manifest_hash FROM world_versions", ())? {
        let Some(hash) = db::text(&row, "manifest_hash").and_then(Hash::parse) else { continue };
        app.index_for_display(&hash);
        let index = lock(&app.index);
        for &id in index.manifest(&hash).unwrap_or_default() {
            if seen.insert(id)
                && let Some(size) = index.size(id)
            {
                live_count += 1;
                live_bytes += size;
            }
        }
    }
    let index = lock(&app.index);
    Ok(json!({
        "objects_count": index.count,
        "objects_on_disk": index.bytes,
        "manifests_count": count,
        "live_objects": live_count,
        "live_bytes": live_bytes,
        "orphan_objects": index.count.saturating_sub(live_count),
        "orphan_bytes": index.bytes.saturating_sub(live_bytes),
        "logical_bytes": logical,
        "dedup_ratio": if live_bytes > 0 { logical as f64 / live_bytes as f64 } else { 0.0 },
    }))
}
