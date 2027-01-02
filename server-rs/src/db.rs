//! The SQLite database. Its tables are exactly the Python server's, so either
//! server can be started on the same data folder.

use std::ops::{Deref, DerefMut};
use std::sync::Mutex;
use std::time::Duration;

use rusqlite::types::ValueRef;
use rusqlite::{Connection, OptionalExtension, Params, Row};
use serde_json::{Map, Value};

use crate::{App, Result, lock, log, util};

pub const SCHEMA: &str = include_str!("schema.sql");
const BUSY: Duration = Duration::from_secs(30);
/// Connections kept open between requests. Opening one reads the whole schema.
const KEEP_OPEN: usize = 2;

pub type Json = Map<String, Value>;

#[derive(Default)]
pub struct Pool(Mutex<Vec<Connection>>);

/// A connection on loan from the pool.
pub struct Db<'a> {
    conn: Option<Connection>,
    pool: &'a Pool,
}

impl Deref for Db<'_> {
    type Target = Connection;
    fn deref(&self) -> &Connection {
        self.conn.as_ref().unwrap()
    }
}

impl DerefMut for Db<'_> {
    fn deref_mut(&mut self) -> &mut Connection {
        self.conn.as_mut().unwrap()
    }
}

impl Drop for Db<'_> {
    fn drop(&mut self) {
        let conn = self.conn.take().unwrap();
        let mut idle = lock(&self.pool.0);
        // One that is still inside a transaction belongs to a request that
        // panicked. Closing it undoes the transaction.
        if idle.len() < KEEP_OPEN && conn.is_autocommit() {
            idle.push(conn);
        }
    }
}

pub fn open(app: &App) -> rusqlite::Result<Connection> {
    let conn = Connection::open(app.db_path())?;
    conn.busy_timeout(BUSY)?;
    conn.set_prepared_statement_cache_capacity(48);
    // WAL: writers don't block readers. A copy of the database must include the
    // -wal and -shm files beside it, or be made with the backup command.
    conn.query_row("PRAGMA journal_mode=WAL", [], |_| Ok(()))?;
    // NORMAL never corrupts the database, but a power cut can undo the last few
    // commits. FULL waits for the disk on every commit.
    conn.execute_batch(&format!(
        "PRAGMA synchronous={}; PRAGMA temp_store=MEMORY; PRAGMA cache_size=-2048; PRAGMA foreign_keys=ON",
        if app.cfg.safe_writes { "FULL" } else { "NORMAL" }
    ))?;
    Ok(conn)
}

impl App {
    /// The pool always keeps a connection, which also keeps SQLite's side files
    /// in place: it couldn't create them again on a full disk.
    pub fn db(&self) -> Result<Db<'_>> {
        let idle = lock(&self.pool.0).pop();
        let conn = match idle {
            Some(conn) => conn,
            None => open(self)?,
        };
        Ok(Db { conn: Some(conn), pool: &self.pool })
    }
}

/// Runs `work` in one write transaction, which an error undoes.
pub fn write<T>(db: &Connection, work: impl FnOnce() -> Result<T>) -> Result<T> {
    db.execute_batch("BEGIN IMMEDIATE")?;
    let result = work().and_then(|value| {
        db.execute_batch("COMMIT")?;
        Ok(value)
    });
    // SQLite may already have undone it, such as when the disk is full.
    if result.is_err() && !db.is_autocommit() {
        let _ = db.execute_batch("ROLLBACK");
    }
    result
}

fn row_json(row: &Row) -> rusqlite::Result<Json> {
    let names = row.as_ref();
    let mut out = Json::new();
    for i in 0..names.column_count() {
        let value = match row.get_ref(i)? {
            ValueRef::Null | ValueRef::Blob(_) => Value::Null,
            ValueRef::Integer(n) => n.into(),
            ValueRef::Real(n) => n.into(),
            ValueRef::Text(t) => String::from_utf8_lossy(t).into(),
        };
        out.insert(names.column_name(i)?.to_owned(), value);
    }
    Ok(out)
}

pub fn rows(db: &Connection, sql: &str, params: impl Params) -> Result<Vec<Json>> {
    let mut statement = db.prepare_cached(sql)?;
    let rows = statement.query_map(params, row_json)?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}

pub fn row(db: &Connection, sql: &str, params: impl Params) -> Result<Option<Json>> {
    Ok(db.prepare_cached(sql)?.query_row(params, row_json).optional()?)
}

pub fn run(db: &Connection, sql: &str, params: impl Params) -> Result<usize> {
    Ok(db.prepare_cached(sql)?.execute(params)?)
}

/// The first column of the first row.
pub fn value<T: rusqlite::types::FromSql>(db: &Connection, sql: &str, params: impl Params) -> Result<Option<T>> {
    let found: Option<Option<T>> = db.prepare_cached(sql)?.query_row(params, |r| r.get(0)).optional()?;
    Ok(found.flatten())
}

pub fn exists(db: &Connection, sql: &str, params: impl Params) -> Result<bool> {
    Ok(db.prepare_cached(sql)?.exists(params)?)
}

pub fn text<'a>(row: &'a Json, name: &str) -> Option<&'a str> {
    row.get(name)?.as_str()
}

pub fn number(row: &Json, name: &str) -> Option<i64> {
    row.get(name)?.as_i64()
}

pub fn audit(
    db: &Connection,
    world: Option<&str>,
    actor: Option<&str>,
    event: &str,
    detail: Option<Value>,
) -> Result<()> {
    run(
        db,
        "INSERT INTO audit_events (world_id, actor_user_id, event_type, detail_json, created_at) \
         VALUES (?, ?, ?, ?, ?)",
        (world, actor, event, detail.map(|d| d.to_string()), util::now()),
    )?;
    Ok(())
}

/// Creates the tables, and adds what was added since to older ones.
pub fn init(app: &App) -> Result<()> {
    let db = app.db()?;
    db.execute_batch(SCHEMA)?;
    let columns = |table: &str| -> Result<Vec<String>> {
        let mut statement = db.prepare("SELECT name FROM pragma_table_info(?)")?;
        let names = statement.query_map([table], |r| r.get(0))?;
        Ok(names.collect::<rusqlite::Result<_>>()?)
    };
    let additions: [(&str, &[(&str, &str)]); 4] = [
        (
            "worlds",
            &[
                ("agreed_heartbeat_seconds", "INTEGER"),
                ("agreed_lease_seconds", "INTEGER"),
                ("lease_unconfirmed", "INTEGER NOT NULL DEFAULT 0"),
                ("lease_requested_at", "INTEGER"),
                ("recovery_owner_account", "TEXT"),
                ("recovery_owner_display", "TEXT"),
                ("recovery_started_at", "INTEGER"),
                ("dirty_max_seconds", "INTEGER NOT NULL DEFAULT 0"),
                ("dirty_expires_at", "INTEGER"),
                ("checkpoint_manifest_hash", "TEXT"),
                ("checkpoint_at", "INTEGER"),
                ("checkpoint_by", "TEXT"),
                ("mod_set_hash", "TEXT"),
                ("mod_set_json", "TEXT"),
                ("lease_needs_json", "TEXT"),
            ],
        ),
        ("world_acl", &[("granted_at", "INTEGER NOT NULL DEFAULT 0"), ("granted_by", "TEXT")]),
        ("users", &[("is_admin", "INTEGER NOT NULL DEFAULT 0"), ("last_used_at", "INTEGER"), ("mod_api", "INTEGER")]),
        ("world_versions", &[("pinned", "INTEGER NOT NULL DEFAULT 0"), ("needs_json", "TEXT")]),
    ];
    for (table, wanted) in additions {
        let there = columns(table)?;
        for (name, kind) in wanted {
            if !there.iter().any(|c| c == name) {
                db.execute_batch(&format!("ALTER TABLE {table} ADD COLUMN {name} {kind}"))?;
                log!("INFO", "migrated {table}: added column {name}");
            }
        }
    }
    db.execute_batch("DROP INDEX IF EXISTS idx_manifest_objects_object; DROP TABLE IF EXISTS manifest_objects")?;
    Ok(())
}
