"""Shared World sync server — MVP.

Single-writer authoritative server for Minecraft world checkout / play / commit.
See Shared_World_Design_Specification.pdf for the full design.

Local development:
    python -m venv .venv
    .\\.venv\\Scripts\\Activate.ps1     # (Windows PowerShell)
    pip install -r requirements.txt
    $env:SHARED_WORLD_DATA = ".\\dev-data"
    python sync_server.py

In production run ``python sync_server.py serve`` from a systemd unit; see
docs/deploy.md. Do not expose the Flask dev server above to the internet.

Authentication: per-user bearer tokens, stored as sha256 hashes in the
``users`` table. If no users are registered the server runs in
unauthenticated dev mode (logs a fat warning every startup). To enable auth,
register a user via the CLI and the server flips to bearer-required mode on
the next request — the dev-mode branch only fires while the table is empty.

    python sync_server.py create-user alice            # prints the token once
    python sync_server.py list-users
    python sync_server.py rotate-token alice           # invalidates the old one
    python sync_server.py delete-user alice

The token printed by ``create-user`` / ``rotate-token`` is the only time it
will ever be visible — only the sha256 is persisted. Each client puts its
own token in ``config/sharedworld-common.toml`` under ``auth_token``.
"""

from __future__ import annotations

import argparse
import errno
import functools
import hashlib
import hmac
import json
import logging
import os
import secrets
import shutil
import sqlite3

# orjson is a Rust-backed JSON parser. We use it on the one path that
# parses multi-MB JSON (POST /api/manifests), where it's measurably
# ~3-4x faster than stdlib on the Pi. Stays optional: if it's not
# installed we silently fall back to stdlib json.
try:
    import orjson as _orjson
except ImportError:  # pragma: no cover
    _orjson = None
import sys
import threading
import time
from pathlib import Path

from flask import (Flask, Response, abort, flash, g, jsonify, make_response,
                   redirect, render_template, request, send_file, session,
                   url_for)

import perf as _perf_mod
import tuning


# ---------------------------------------------------------------------------
# Configuration
# ---------------------------------------------------------------------------

# Server release version. Bumped manually on each release; surfaced in
# /api/health and in the dashboard footer so 'what version is the Pi
# running?' is one curl / one page-load away.
SERVER_VERSION = "2.0.0"

DATA_DIR = Path(os.environ.get("SHARED_WORLD_DATA", "./dev-data")).resolve()
DB_PATH = DATA_DIR / "shared_world.sqlite"
OBJECTS_DIR = DATA_DIR / "objects"
MANIFESTS_DIR = DATA_DIR / "manifests"
LOGS_DIR = DATA_DIR / "logs"

# Cap on a single object upload. Region files in vanilla Minecraft top out
# around 8 MiB, so the default is generous; tighten on the Pi if needed.
MAX_OBJECT_BYTES = int(os.environ.get("SHARED_WORLD_MAX_OBJECT_BYTES", 64 * 1024 * 1024))
# Keep the most recent N versions per world; older world_versions rows are
# pruned after a successful commit. The objects they referenced become
# unreferenced and are reclaimed by the object GC. 0 disables pruning.
RETAIN_VERSIONS = int(os.environ.get("SHARED_WORLD_RETAIN_VERSIONS", 50))
# Stream buffer size for PUT /api/objects/<hash> and POST /api/objects/_batch.
# 1 MiB cuts the Python ↔ socket round-trip count to ~1 per region file on
# upload; smaller values bottleneck on per-call overhead, larger values just
# eat RAM with no further win since SD writes still happen in 4 KiB pages.
UPLOAD_CHUNK_BYTES = int(os.environ.get("SHARED_WORLD_UPLOAD_CHUNK", 1024 * 1024))
# Run object/manifest GC on a background thread after every commit. Disable
# with =0 to make GC manual-only (admin button / CLI).
AUTO_GC_AFTER_COMMIT = int(os.environ.get("SHARED_WORLD_AUTO_GC", 1))
# Settings that depend on how fast this machine is. See docs/tuning.md.
TUNING = tuning.load()
# How long a request waits for another request's database write to finish.
DB_BUSY_SECONDS = 30


# ---------------------------------------------------------------------------
# Schema (spec §1.4, §4.8)
# ---------------------------------------------------------------------------

SCHEMA = """
CREATE TABLE IF NOT EXISTS users (
    user_id           TEXT PRIMARY KEY,
    display_name      TEXT NOT NULL,
    auth_secret_hash  TEXT NOT NULL,
    created_at        INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS world_acl (
    world_id    TEXT NOT NULL,
    user_id     TEXT NOT NULL,
    role        TEXT NOT NULL,            -- 'owner' | 'player'
    granted_at  INTEGER NOT NULL DEFAULT 0,
    granted_by  TEXT,                     -- admin user_id who issued the grant
    PRIMARY KEY (world_id, user_id)
);

CREATE TABLE IF NOT EXISTS worlds (
    world_id                 TEXT PRIMARY KEY,
    display_name             TEXT NOT NULL,
    current_version          INTEGER NOT NULL,
    -- sha256 of the canonical manifest JSON for the current version.
    -- Empty string when current_version = 0 (world has no commits yet).
    current_manifest_hash    TEXT NOT NULL,
    state                    TEXT NOT NULL,                        -- AVAILABLE | LEASED | UPLOADING | COMMITTING | DIRTY
    lease_owner_account      TEXT,
    lease_owner_display_name TEXT,
    lease_token_hash         TEXT,
    lease_sequence           INTEGER NOT NULL DEFAULT 0,
    lease_expires_at         INTEGER,
    -- Lease contract declared by the client at acquire time. Server clamps
    -- to a sane band and uses agreed_lease_seconds for renew durations
    -- instead of a global default.
    agreed_heartbeat_seconds INTEGER,
    agreed_lease_seconds     INTEGER,
    -- 1 until the first check-in of a holder who had nothing to save. Their
    -- game only opens the world after that, so if it never comes there are no
    -- changes to wait for.
    lease_unconfirmed        INTEGER NOT NULL DEFAULT 0,
    -- When the holder asked for the lease, in milliseconds by their clock.
    lease_requested_at       INTEGER,
    -- DIRTY state metadata. Populated when a PLAY lease expires without a
    -- clean release — the previous holder has uncommitted local changes
    -- and gets first refusal on a recovery acquire; foreign accounts are
    -- locked out with 423 Locked until recovery completes.
    recovery_owner_account   TEXT,
    recovery_owner_display   TEXT,
    recovery_started_at      INTEGER,
    dirty_max_seconds        INTEGER NOT NULL DEFAULT 0,            -- 0 = never auto-expire
    dirty_expires_at         INTEGER,
    -- Mid-play checkpoint pointer (see /api/worlds/<id>/checkpoint).
    -- Cleared on commit / discard / admin promote.
    checkpoint_manifest_hash TEXT,
    checkpoint_at            INTEGER,
    checkpoint_by            TEXT,
    -- Mod-set drift detection. Updated on every commit and checkpoint.
    -- mod_set_json is a JSON array of mod IDs (sorted, lowercase); the
    -- hash is sha256 of the IDs joined with newlines. Null on worlds that
    -- have only been committed by clients pre-dating this field.
    mod_set_hash             TEXT,
    mod_set_json             TEXT,
    -- What the version that the current lease leads to will need; see
    -- "Keeping worlds intact". Kept while DIRTY, for a promoted autosave.
    lease_needs_json         TEXT,
    created_at               INTEGER NOT NULL,
    updated_at               INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS world_versions (
    world_id          TEXT NOT NULL,
    version           INTEGER NOT NULL,
    -- sha256 of the canonical manifest JSON for this version.
    manifest_hash     TEXT NOT NULL,
    created_by        TEXT NOT NULL,
    created_at        INTEGER NOT NULL,
    total_size_bytes  INTEGER NOT NULL,
    parent_version    INTEGER,
    notes             TEXT,
    -- Pinned versions are exempt from retention pruning. Admins set
    -- this via the world detail dashboard to protect a known-good
    -- snapshot from disappearing once 50 more versions land on top.
    pinned            INTEGER NOT NULL DEFAULT 0,
    -- The mods and Minecraft version it takes to play this version without
    -- damaging it, as JSON. Null if the owner hasn't played since the server
    -- started to keep track.
    needs_json        TEXT,
    PRIMARY KEY (world_id, version)
);

-- Manifests: content-addressed by sha256 of canonical JSON. The JSON
-- itself lives on disk at manifests/<aa>/<hash>.json so the DB row is just
-- the index entry.
CREATE TABLE IF NOT EXISTS manifests (
    hash         TEXT PRIMARY KEY,
    size_bytes   INTEGER NOT NULL,    -- sum of referenced objects' sizes
    entry_count  INTEGER NOT NULL,
    created_at   INTEGER NOT NULL
);

-- v1.1.2 removed the manifest_objects denormalisation table. GC and the
-- dashboard derive the live-object set by parsing manifest JSON files
-- on disk (cached in memory). Old installs that still have the table
-- get it dropped by _migrate() on startup.

CREATE TABLE IF NOT EXISTS audit_events (
    event_id      INTEGER PRIMARY KEY AUTOINCREMENT,
    world_id      TEXT,
    actor_user_id TEXT,
    event_type    TEXT NOT NULL,
    detail_json   TEXT,
    created_at    INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS storage_objects (
    sha256     TEXT PRIMARY KEY,
    size_bytes INTEGER NOT NULL,
    ref_count  INTEGER NOT NULL DEFAULT 0,
    path       TEXT NOT NULL,
    created_at INTEGER NOT NULL
);

-- World invites: a short numeric code an owner/admin generates and hands
-- to someone they want to add as a 'player' on a specific world. Codes
-- are stored hashed (the plain code is shown once at creation time and
-- never persisted). Only one un-redeemed code per world is kept alive —
-- generating a new code invalidates the previous one.
CREATE TABLE IF NOT EXISTS world_invites (
    code_hash   TEXT PRIMARY KEY,        -- sha256(code) hex
    world_id    TEXT NOT NULL,
    created_by  TEXT NOT NULL,           -- user_id
    created_at  INTEGER NOT NULL,
    expires_at  INTEGER NOT NULL,
    redeemed_at INTEGER,
    redeemed_by TEXT
);
CREATE INDEX IF NOT EXISTS idx_invites_world ON world_invites(world_id);
CREATE INDEX IF NOT EXISTS idx_invites_expires ON world_invites(expires_at);
"""


def ensure_storage() -> None:
    for path in (DATA_DIR, OBJECTS_DIR, MANIFESTS_DIR, LOGS_DIR):
        path.mkdir(parents=True, exist_ok=True)


def init_db() -> None:
    with sqlite3.connect(DB_PATH) as conn:
        conn.executescript(SCHEMA)
        _migrate(conn)


def _migrate(conn: sqlite3.Connection) -> None:
    """Idempotent ALTER TABLEs for columns added after the initial schema.

    SQLite's CREATE TABLE IF NOT EXISTS does not patch existing tables, so
    every new column needs an additive migration here. Each check is
    structured so re-runs on an already-migrated DB are no-ops.
    """
    cols = {row[1] for row in conn.execute("PRAGMA table_info(worlds)").fetchall()}
    additions = [
        ("agreed_heartbeat_seconds", "INTEGER"),
        ("agreed_lease_seconds",     "INTEGER"),
        ("lease_unconfirmed",        "INTEGER NOT NULL DEFAULT 0"),
        ("lease_requested_at",       "INTEGER"),
        ("recovery_owner_account",   "TEXT"),
        ("recovery_owner_display",   "TEXT"),
        ("recovery_started_at",      "INTEGER"),
        ("dirty_max_seconds",        "INTEGER NOT NULL DEFAULT 0"),
        ("dirty_expires_at",         "INTEGER"),
        # Mid-play checkpoint pointer. Points at the last manifest the
        # current lease-holder uploaded via /checkpoint. Cleared on commit
        # (the commit incorporates it) or on /recovery/discard. Survives
        # the LEASED → DIRTY transition so an admin can promote it after
        # the holder disconnects without their cooperation.
        ("checkpoint_manifest_hash", "TEXT"),
        ("checkpoint_at",            "INTEGER"),
        ("checkpoint_by",            "TEXT"),
        ("mod_set_hash",             "TEXT"),
        ("mod_set_json",             "TEXT"),
        ("lease_needs_json",         "TEXT"),
    ]
    for name, decl in additions:
        if name not in cols:
            conn.execute(f"ALTER TABLE worlds ADD COLUMN {name} {decl}")
            logging.info("migrated worlds: added column %s", name)

    # v1.1.2: the manifest_objects denormalised table is no longer
    # written or read — the GC and the dashboard now parse manifest
    # JSON files on disk via the per-manifest in-memory cache. Drop
    # the table and its index if they survived a 1.1.0/1.1.1 install.
    # Idempotent (DROP IF EXISTS); the previous backfill migration is
    # gone (it served the opposite direction and would no-op anyway).
    tables = {row[0] for row in conn.execute(
        "SELECT name FROM sqlite_master WHERE type='table'").fetchall()}
    if "manifest_objects" in tables:
        logging.info("v1.1.2 migration: dropping unused manifest_objects table")
        conn.execute("DROP INDEX IF EXISTS idx_manifest_objects_object")
        conn.execute("DROP TABLE manifest_objects")

    acl_cols = {row[1] for row in conn.execute("PRAGMA table_info(world_acl)").fetchall()}
    if "granted_at" not in acl_cols:
        conn.execute("ALTER TABLE world_acl ADD COLUMN granted_at INTEGER NOT NULL DEFAULT 0")
        logging.info("migrated world_acl: added column granted_at")
    if "granted_by" not in acl_cols:
        conn.execute("ALTER TABLE world_acl ADD COLUMN granted_by TEXT")
        logging.info("migrated world_acl: added column granted_by")

    user_cols = {row[1] for row in conn.execute("PRAGMA table_info(users)").fetchall()}
    user_additions = [
        ("is_admin",      "INTEGER NOT NULL DEFAULT 0"),
        ("last_used_at",  "INTEGER"),
        # The API version of the mod they last used; null if not seen since.
        ("mod_api",       "INTEGER"),
    ]
    for name, decl in user_additions:
        if name not in user_cols:
            conn.execute(f"ALTER TABLE users ADD COLUMN {name} {decl}")
            logging.info("migrated users: added column %s", name)

    version_cols = {row[1] for row in conn.execute(
        "PRAGMA table_info(world_versions)").fetchall()}
    if "pinned" not in version_cols:
        conn.execute("ALTER TABLE world_versions ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
        logging.info("migrated world_versions: added column pinned")
    if "needs_json" not in version_cols:
        conn.execute("ALTER TABLE world_versions ADD COLUMN needs_json TEXT")
        logging.info("migrated world_versions: added column needs_json")


def get_db() -> sqlite3.Connection:
    conn = getattr(g, "_db", None)
    if conn is None:
        conn = sqlite3.connect(DB_PATH, isolation_level=None, timeout=DB_BUSY_SECONDS)
        conn.row_factory = sqlite3.Row
        # WAL: writers don't block readers, faster on SD-card, but the database
        # is now a triple of files on disk: shared_world.sqlite,
        # shared_world.sqlite-wal, shared_world.sqlite-shm. Cold backups
        # (rsync, cp -a) must capture ALL THREE atomically or use SQLite's
        # online backup API (`sqlite3 source ".backup dest"`). Copying only
        # the main .sqlite file gives you a possibly-stale snapshot that
        # silently loses recent commits.
        conn.execute("PRAGMA journal_mode=WAL")
        # NORMAL never corrupts the database, but a power cut can undo the
        # last few commits. FULL waits for the disk on every commit, so a
        # save the player was told is finished stays finished.
        conn.execute("PRAGMA synchronous="
                     + ("FULL" if TUNING.safe_writes else "NORMAL"))
        # In-memory temp objects (not currently used after the temp-table
        # approach was reverted, but kept on so future analytical
        # queries don't accidentally spill to the SD card).
        conn.execute("PRAGMA temp_store=MEMORY")
        # Bigger page cache so the live-set join in /admin storage stats
        # and the storage_objects scan in /api/objects/missing don't
        # re-fault every page off the SD card. Negative value means
        # KiB (32 MiB here). Pi Zero W has 512 MiB total — 32 MiB is
        # generous but not wasteful.
        conn.execute("PRAGMA cache_size=-32768")
        conn.execute("PRAGMA foreign_keys=ON")
        g._db = conn
    return conn


def now_seconds() -> int:
    return int(time.time())


def hash_token(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


# ---------------------------------------------------------------------------
# Object / manifest storage helpers
# ---------------------------------------------------------------------------

_HEX64_RE = __import__("re").compile(r"^[0-9a-f]{64}$").match


def _valid_hash(h: str | None) -> bool:
    """64-char lowercase sha256 hex. Matches the encoding the mod's
    Hashing.hex() emits and the canonical-JSON manifest contains.

    Hot path on the Pi: a chunk-aware manifest can carry tens of thousands
    of hashes. Precompiled regex match is ~10× faster than the per-char
    generator-comprehension form."""
    return h is not None and bool(_HEX64_RE(h))


def _object_path(hash_hex: str) -> Path:
    """`objects/<aa>/<full-hash>` — the fan-out keeps a single directory
    from holding millions of inodes on the SD card."""
    return OBJECTS_DIR / hash_hex[:2] / hash_hex


def _manifest_path(hash_hex: str) -> Path:
    return MANIFESTS_DIR / hash_hex[:2] / f"{hash_hex}.json"


# Path traversal rules — must match ManifestPaths.validate in the mod.
# Server applies them on every incoming manifest as defense in depth; a
# manifest that fails here is rejected with 400.
def _valid_manifest_path(path: str) -> bool:
    if not path or len(path) > 1024: return False
    if path.startswith("/") or path.endswith("/"): return False
    if "//" in path or "\\" in path or "\0" in path: return False
    if len(path) >= 2 and path[1] == ":": return False
    for seg in path.split("/"):
        if not seg or seg == "." or seg == "..": return False
    return True


def hash_secret(token: str) -> str:
    """Hash for a user's bearer secret stored in the {@code users} table.

    Kept as a separate name from {@code hash_token} (which hashes lease
    tokens) so a future change to one storage policy doesn't accidentally
    propagate to the other.
    """
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def _normalise_mod_set(raw):
    """Take the wire-format mod_set list, dedupe + sort + lower-case the
    entries, and return (json_text, hash_hex). Returns (None, None) if the
    input is missing, empty, or not a list of strings — callers leave the
    column alone in that case rather than overwriting a previously-known
    set with nothing. The hash format matches the mod's ModSet.current().
    """
    if not isinstance(raw, list):
        return None, None
    ids = []
    for item in raw:
        if isinstance(item, str) and item:
            ids.append(item.lower())
    if not ids:
        return None, None
    ids = sorted(set(ids))
    digest = hashlib.sha256("\n".join(ids).encode("utf-8")).hexdigest()
    return json.dumps(ids, separators=(",", ":"), ensure_ascii=False), digest


def _lazy_transition(db: sqlite3.Connection, world_id: str) -> None:
    """Promote a world's state when its timers have elapsed.

    Called at the top of every endpoint that needs a current view of state.
    Two transitions are handled here; both are conservative and idempotent:

    ``LEASED``/``UPLOADING`` → ``DIRTY``
        Lease expired before commit/release. The holder owes us a recovery
        upload of their local cache; we preserve their identity in
        ``recovery_owner_*`` and clear the lease fields. Foreign accounts
        will get 423 Locked on ``lease/acquire`` until recovery completes.

    ``LEASED`` → ``AVAILABLE``
        The same, but the holder never checked in, so they never opened the
        world. Their request may have arrived after they gave up on it.

    ``DIRTY`` → ``AVAILABLE``
        ``dirty_expires_at`` elapsed (configurable per world; 0/NULL means
        the dirty state is sticky forever — recovery is the only exit).
    """
    now = now_seconds()
    row = db.execute(
        "SELECT state, lease_expires_at, dirty_expires_at, lease_unconfirmed, "
        "       lease_owner_account, lease_owner_display_name "
        "  FROM worlds WHERE world_id = ?", (world_id,)).fetchone()
    if row is None:
        return
    if (row["state"] == "LEASED" and row["lease_unconfirmed"]
            and (row["lease_expires_at"] or 0) < now):
        cur = db.execute(
            "UPDATE worlds "
            "   SET state='AVAILABLE', lease_owner_account = NULL, "
            "       lease_owner_display_name = NULL, lease_token_hash = NULL, "
            "       lease_expires_at = NULL, lease_unconfirmed = 0, "
            "       agreed_heartbeat_seconds = NULL, agreed_lease_seconds = NULL, "
            "       updated_at = ? "
            " WHERE world_id = ? AND state = 'LEASED' AND lease_unconfirmed = 1 "
            "   AND COALESCE(lease_expires_at, 0) < ?",
            (now, world_id, now),
        )
        if cur.rowcount == 1:
            write_audit(db, world_id, row["lease_owner_account"], "unused_lease_expired")
        return
    if row["state"] in ("LEASED", "UPLOADING") and (row["lease_expires_at"] or 0) < now:
        cur = db.execute(
            "UPDATE worlds "
            "   SET state='DIRTY', "
            "       recovery_owner_account = lease_owner_account, "
            "       recovery_owner_display = lease_owner_display_name, "
            "       recovery_started_at = ?, "
            "       dirty_expires_at = CASE WHEN dirty_max_seconds > 0 "
            "                                THEN ? + dirty_max_seconds "
            "                                ELSE NULL END, "
            "       lease_owner_account = NULL, "
            "       lease_owner_display_name = NULL, "
            "       lease_token_hash = NULL, "
            "       lease_expires_at = NULL, "
            "       agreed_heartbeat_seconds = NULL, "
            "       agreed_lease_seconds = NULL, "
            "       updated_at = ? "
            # Re-check the expiry: another request may have renewed the lease
            # since the SELECT above.
            " WHERE world_id = ? AND state IN ('LEASED', 'UPLOADING') "
            "   AND COALESCE(lease_expires_at, 0) < ?",
            (now, now, now, world_id, now),
        )
        if cur.rowcount != 1:
            return
        write_audit(db, world_id, row["lease_owner_account"], "lease_expired_to_dirty",
                    {"owner_display": row["lease_owner_display_name"]})
        logging.info("world %s: lease expired -> DIRTY (owner=%s)",
                     world_id, row["lease_owner_account"])
    elif (row["state"] == "DIRTY"
          and row["dirty_expires_at"] is not None
          and row["dirty_expires_at"] < now):
        cur = db.execute(
            "UPDATE worlds "
            "   SET state='AVAILABLE', "
            "       recovery_owner_account = NULL, "
            "       recovery_owner_display = NULL, "
            "       recovery_started_at = NULL, "
            "       dirty_expires_at = NULL, "
            "       updated_at = ? "
            " WHERE world_id = ? AND state='DIRTY' AND dirty_expires_at < ?",
            (now, world_id, now),
        )
        if cur.rowcount != 1:
            return
        write_audit(db, world_id, None, "dirty_expired_to_available")
        logging.info("world %s: dirty window elapsed -> AVAILABLE", world_id)


def write_audit(db: sqlite3.Connection, world_id: str | None, actor: str | None,
                event_type: str, detail: dict | None = None) -> None:
    db.execute(
        "INSERT INTO audit_events (world_id, actor_user_id, event_type, detail_json, created_at) "
        "VALUES (?, ?, ?, ?, ?)",
        (world_id, actor, event_type,
         json.dumps(detail) if detail else None, now_seconds()),
    )


# ---------------------------------------------------------------------------
# Startup recovery (spec §3.3, §4.9)
# ---------------------------------------------------------------------------

def startup_recovery() -> None:
    """Reconcile in-flight uploads/commits after a restart.

    - Worlds stuck in UPLOADING whose lease has expired drop to DIRTY —
      the client's local cache holds uncommitted changes and only they
      can recover. Foreign accounts get 423 Locked until they do.
    - Worlds stuck in UPLOADING with a still-valid lease drop back to
      LEASED so the client can retry within its existing token window.
    - Worlds stuck in COMMITTING drop to AVAILABLE; commit either landed
      atomically or didn't, and the world's current_version row already
      reflects whichever side of the transaction won.
    - Uploads in STARTED/RECEIVING are marked ABANDONED and their staging
      files removed.
    - Staging files on disk with no matching upload row are removed.

    Critically, current_version of every world is left untouched — a
    partially uploaded version never becomes current (spec §1.2 invariant).
    """
    logging.info("startup recovery: scanning for stuck uploads/commits")
    now = now_seconds()
    with sqlite3.connect(DB_PATH) as conn:
        conn.row_factory = sqlite3.Row

        for row in conn.execute(
            "SELECT world_id, state, lease_expires_at, "
            "       lease_owner_account, lease_owner_display_name, dirty_max_seconds "
            "  FROM worlds WHERE state IN ('UPLOADING', 'COMMITTING')"
        ).fetchall():
            expired = (row["lease_expires_at"] or 0) < now
            if row["state"] == "UPLOADING" and expired:
                # Preserve recovery_owner so the client can resume after restart.
                dirty_exp = (now + row["dirty_max_seconds"]
                             if row["dirty_max_seconds"] else None)
                conn.execute(
                    "UPDATE worlds SET state='DIRTY', "
                    "    recovery_owner_account=?, recovery_owner_display=?, "
                    "    recovery_started_at=?, dirty_expires_at=?, "
                    "    lease_owner_account=NULL, lease_owner_display_name=NULL, "
                    "    lease_token_hash=NULL, lease_expires_at=NULL, "
                    "    agreed_heartbeat_seconds=NULL, agreed_lease_seconds=NULL, "
                    "    updated_at=? WHERE world_id=?",
                    (row["lease_owner_account"], row["lease_owner_display_name"],
                     now, dirty_exp, now, row["world_id"]),
                )
                logging.info("recovered world %s: UPLOADING expired -> DIRTY (owner=%s)",
                             row["world_id"], row["lease_owner_account"])
            elif expired:
                conn.execute(
                    "UPDATE worlds SET state='AVAILABLE', lease_owner_account=NULL, "
                    "lease_owner_display_name=NULL, lease_token_hash=NULL, "
                    "lease_expires_at=NULL, "
                    "agreed_heartbeat_seconds=NULL, agreed_lease_seconds=NULL, "
                    "updated_at=? WHERE world_id=?",
                    (now, row["world_id"]),
                )
                logging.info("recovered world %s: %s -> AVAILABLE", row["world_id"], row["state"])
            else:
                conn.execute(
                    "UPDATE worlds SET state='LEASED', updated_at=? WHERE world_id=?",
                    (now, row["world_id"]),
                )
                logging.info("recovered world %s: %s -> LEASED", row["world_id"], row["state"])

        # storage_objects row-without-file drift sweep. If someone wiped
        # objects/ manually (or restored a backup without the contents),
        # we'd otherwise tell uploaders "I have this" when asked, never
        # accept the bytes, and serve 404s to downloaders. Self-heal by
        # dropping rows whose files are gone so the next upload re-stores.
        ghost_rows = []
        for r in conn.execute("SELECT sha256, size_bytes FROM storage_objects").fetchall():
            sha = r["sha256"]
            # A power cut can leave a file empty or cut short, so compare
            # sizes as well as checking that the file is there.
            try:
                size = _object_path(sha).stat().st_size
            except FileNotFoundError:
                size = -1
            if size != r["size_bytes"]:
                ghost_rows.append(sha)
        if ghost_rows:
            logging.warning(
                "startup: %d storage_objects row(s) reference missing or damaged files; "
                "purging so re-uploads can heal", len(ghost_rows))
            conn.executemany(
                "DELETE FROM storage_objects WHERE sha256 = ?",
                [(h,) for h in ghost_rows])
            # Their manifest_objects rows stay — they correctly say
            # "manifest X needs object Y". With Y now absent from the
            # storage_objects index, future commits referencing manifests
            # that touch Y will fail loudly at POST /api/manifests
            # (the existence check), instead of silently 404-ing later.

        # Object / manifest tmp sweep. PUT /api/objects/<hash> and
        # POST /api/manifests both write to .tmp.<rand> and atomic-rename.
        # A crash mid-PUT leaves a .tmp file with no DB row; sweep them so
        # the SD card doesn't accumulate orphans across restarts.
        for root in (OBJECTS_DIR, MANIFESTS_DIR):
            if not root.exists():
                continue
            for entry in root.rglob("*.tmp.*"):
                if entry.is_file():
                    try:
                        entry.unlink()
                        logging.info("removed orphan tmp file %s", entry)
                    except OSError:
                        pass

        conn.commit()

        # Full object/manifest GC on startup. Cheap (one pass of SQL +
        # indexed lookups), and reclaims anything orphaned by a crash
        # mid-commit on the previous run. Safe here: no request can be
        # in flight yet.
        if AUTO_GC_AFTER_COMMIT:
            gc_conn = sqlite3.connect(DB_PATH, isolation_level=None, timeout=DB_BUSY_SECONDS)
            gc_conn.row_factory = sqlite3.Row
            try:
                _delete_abandoned_shares(gc_conn)
                result = _gc_objects_and_manifests(gc_conn)
                if result["removed_objects"] or result["removed_manifests"]:
                    logging.info(
                        "startup gc: -%d objects (%.2f MiB) -%d manifests (%.1f KiB)",
                        result["removed_objects"],
                        result["freed_object_bytes"] / 1024 / 1024,
                        result["removed_manifests"],
                        result["freed_manifest_bytes"] / 1024)
            except Exception as e:
                logging.warning("startup gc failed: %s", e)
            finally:
                gc_conn.close()


# ---------------------------------------------------------------------------
# Flask app
# ---------------------------------------------------------------------------

app = Flask(__name__)

# Always-on per-request profiler. Cost: ~1µs of perf_counter() per request
# plus a deque append; background daemon thread flushes to JSONL off the
# request path. Disable with SHARED_WORLD_PROFILER=off.
profiler = _perf_mod.make_profiler(LOGS_DIR)
app.wsgi_app = _perf_mod.WsgiMiddleware(app.wsgi_app, profiler)


def _is_disk_full(err: BaseException) -> bool:
    # SQLite undoes the transaction itself when it runs out of space. Our own
    # ROLLBACK then fails, and hides the reason behind it.
    if err.__context__ is not None and _is_disk_full(err.__context__):
        return True
    if isinstance(err, OSError):
        return err.errno in (errno.ENOSPC, getattr(errno, "EDQUOT", errno.ENOSPC))
    if not isinstance(err, sqlite3.OperationalError):
        return False
    if "disk is full" in str(err):
        return True
    # Depending on which file couldn't grow, SQLite may only say "disk I/O error".
    try:
        return "disk I/O" in str(err) and shutil.disk_usage(DATA_DIR).free < 1024 * 1024
    except OSError:
        return False


@app.errorhandler(Exception)
def _api_error_to_json(err):
    """Make every /api/* error response a clean JSON body.

    Flask's default error handler renders an HTML page (the one you see
    when you hit a 404 in a browser). SyncClient's fallback already
    tries to parse {error, message} JSON; without this hook, /api/*
    aborts deliver the HTML page to the mod, which then shows
    '<!doctype html>...' as the error string. With this hook, every
    /api/* 4xx/5xx is a small JSON object like {error: "Conflict",
    message: "world is not available"}.
    """
    from werkzeug.exceptions import HTTPException as _HE
    if not request.path.startswith("/api/"):
        # Admin dashboard / static / login keep their HTML pages.
        if isinstance(err, _HE):
            return err
        raise err
    if isinstance(err, _HE):
        return jsonify({"error": err.name, "message": err.description}), err.code
    if _is_disk_full(err):
        logging.error("disk full while serving %s: %s", request.path, err)
        try:
            # Empty SQLite's log, so that the space it already has can take
            # the next small writes, such as keeping a player's lease alive.
            get_db().execute("PRAGMA wal_checkpoint(RESTART)")
        except sqlite3.Error as e:
            logging.warning("could not empty the database log: %s", e)
        try:
            # Read the rest, or the client sees a dropped connection instead
            # of this answer.
            while request.stream.read(UPLOAD_CHUNK_BYTES):
                pass
        except (OSError, _HE):
            pass
        return jsonify({"error": "Insufficient Storage",
                        "message": "the sync server's disk is full"}), 507
    # Anything not HTTPException is an unexpected server error.
    logging.exception("unhandled exception serving %s", request.path)
    return jsonify({"error": "Internal Server Error", "message": str(err)}), 500


def _load_or_create_secret_key() -> bytes:
    """Persist Flask's session signing key on disk so restarts don't log
    every admin out. {@code SHARED_WORLD_SECRET_KEY} env var wins if set;
    otherwise we generate once and stash next to the database."""
    env = os.environ.get("SHARED_WORLD_SECRET_KEY", "").strip()
    if env:
        return env.encode("utf-8")
    key_path = DATA_DIR / "secret_key.bin"
    if key_path.exists():
        return key_path.read_bytes()
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    key = secrets.token_bytes(32)
    key_path.write_bytes(key)
    try:
        os.chmod(key_path, 0o600)
    except OSError:
        pass  # Windows or restricted FS — best effort
    return key


app.secret_key = _load_or_create_secret_key()


@app.teardown_appcontext
def _close_db(_exc):
    conn = g.pop("_db", None)
    if conn is not None:
        conn.close()


def _any_users_registered(db: sqlite3.Connection) -> bool:
    return db.execute("SELECT 1 FROM users LIMIT 1").fetchone() is not None


@app.before_request
def _check_auth():
    """Per-user bearer authentication.

    The {@code users} table being empty means the server is in dev mode —
    every request is anonymous and the body's self-declared {@code account}
    is trusted. As soon as any user is registered (via the CLI), this
    branch starts requiring a bearer that matches a user row by sha256
    hash. The resolved identity is then bound to {@code g.user_id} /
    {@code g.user_display} so endpoints can authorise from the bearer
    rather than from claims in the request body.
    """
    if request.path == "/api/health":
        return
    # Admin dashboard paths use Flask sessions, not API bearer tokens. The
    # @admin_required decorator on each view enforces auth there; this
    # before_request hook is for /api/* only.
    if request.path.startswith("/admin") or request.path.startswith("/static"):
        _csrf_check()
        return
    if (_said_api() or 1) < OLDEST_API:
        abort(412, "This server needs a newer Shared World mod")
    g.user_id = None
    g.user_display = None
    db = get_db()
    if not _any_users_registered(db):
        return  # dev mode — no users, no auth
    header = request.headers.get("Authorization", "")
    if not header.startswith("Bearer "):
        abort(401, "bearer token required")
    bearer = header[7:].strip()
    row = db.execute(
        "SELECT user_id, display_name, last_used_at FROM users WHERE auth_secret_hash = ?",
        (hash_secret(bearer),),
    ).fetchone()
    if row is None:
        abort(401, "invalid bearer token")
    g.user_id = row["user_id"]
    g.user_display = row["display_name"]
    # Token-usage tracking for the dashboard ("last used 5m ago"). Once a
    # minute is enough, and keeps read requests from queuing for the
    # database write lock.
    now = now_seconds()
    if (row["last_used_at"] or 0) < now - 60:
        try:
            if _said_api() is not None:
                _remember_api(db, row["user_id"], _said_api())
            db.execute("UPDATE users SET last_used_at = ? WHERE user_id = ?",
                       (now, row["user_id"]))
        except sqlite3.OperationalError as e:
            # A full disk must not stop people from downloading their worlds.
            logging.warning("could not note when %s was last seen: %s", row["user_id"], e)


def _csrf_check():
    """CSRF protection for admin form posts. Double-submit cookie pattern
    as of v1.1.12: the `csrf` cookie must match the X-CSRF-Token header
    (htmx) or the csrf_token form field (legacy POST).

    Legacy fallback: if the cookie is absent (e.g. an admin signed in
    before the v1.1.12 deploy), fall back to verifying against the
    Flask-session-stored token. This keeps mid-upgrade sessions working
    until the admin logs out and back in.

    Login is exempt: no authenticated session yet, and CSRF on a
    credential POST has no useful threat model.
    """
    if request.method != "POST":
        return
    if request.path == "/admin/login":
        return
    submitted = (request.form.get("csrf_token")
                 or request.headers.get("X-CSRF-Token", ""))
    cookie_token = request.cookies.get(ADMIN_CSRF_COOKIE, "")
    if cookie_token and submitted and hmac.compare_digest(cookie_token, submitted):
        return
    # Legacy: pre-v1.1.12 sessions verified against session['csrf'].
    legacy = session.get("csrf")
    if legacy and submitted and hmac.compare_digest(legacy, submitted):
        return
    abort(403, "csrf token mismatch")


@app.context_processor
def _inject_csrf():
    """Make {{ csrf_token }} usable in every Jinja template. Reads the
    csrf cookie (set on login) so the value matches what _csrf_check
    will look for. Falls back to the legacy session-stored token for
    in-flight pre-v1.1.12 sessions."""
    return {"csrf_token": (request.cookies.get(ADMIN_CSRF_COOKIE)
                           or session.get("csrf", ""))}


@app.context_processor
def _inject_version():
    """Surface the server version to every template (rendered in the
    footer by base.html). Keeps 'what version is this running?'
    answerable from any admin page without an /api/health curl."""
    return {"server_version": SERVER_VERSION}


# ---------------------------------------------------------------------------
# Stateless admin auth + CSRF cookies (v1.1.12 — see admin-wire-contract.md)
# ---------------------------------------------------------------------------
# Two HMAC-signed cookies, no server-side session store. The signing key
# is the same SECRET_KEY Flask sessions used to ride on, so a rotate
# invalidates both layers atomically.
#
# `admin_auth`:
#   - HttpOnly, Secure (over HTTPS), SameSite=Lax.
#   - Value: "v1.<b64u(payload)>.<b64u(hmac_sha256(SECRET, 'v1.'+b64u(payload)))>"
#   - Payload: {"uid": "<user_id>", "iat": <unix>, "exp": <unix+ADMIN_SESSION_TTL>}
#   - Verifier: split on '.', recompute MAC, constant-time compare; decode
#     JSON; check exp > now. Returns the uid on success, None on any
#     failure. No DB read in the verifier — the row lookup happens in
#     admin_required as a separate, optional liveness check.
#
# `csrf`:
#   - NOT HttpOnly (must be readable by JS so hx-headers can echo it),
#     Secure, SameSite=Strict. Random 32 bytes. Pairs with the auth
#     cookie — issued on login, cleared on logout. No signing — its sole
#     purpose is double-submit (cookie == header) verification.
#
# Rust-port note: every cookie operation here ports trivially to axum
# (`tower_cookies::Cookie::build(...).http_only(true)...`). The HMAC is
# stdlib in both. There is no Flask-ism in the wire shape.

ADMIN_AUTH_COOKIE = "admin_auth"
ADMIN_CSRF_COOKIE = "csrf"
ADMIN_SESSION_TTL = 24 * 3600  # seconds


def _b64u(b: bytes) -> str:
    """URL-safe base64 with no padding — matches what most signed-cookie
    libraries do, and what the Rust port will produce."""
    import base64
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode("ascii")


def _b64u_decode(s: str) -> bytes:
    import base64
    pad = "=" * (-len(s) % 4)
    return base64.urlsafe_b64decode(s + pad)


def _sign_admin_auth(user_id: str) -> str:
    """Build a v1 signed-cookie value for the given admin user."""
    now = int(time.time())
    payload = {"uid": user_id, "iat": now, "exp": now + ADMIN_SESSION_TTL}
    body = _b64u(json.dumps(payload, separators=(",", ":")).encode("utf-8"))
    signed = "v1." + body
    mac = hmac.new(app.secret_key, signed.encode("ascii"),
                   hashlib.sha256).digest()
    return signed + "." + _b64u(mac)


def _verify_admin_auth(cookie_value: str | None) -> str | None:
    """Reverse of _sign_admin_auth. Returns the uid if every check passes,
    None otherwise. Constant-time MAC compare to prevent timing leaks."""
    if not cookie_value:
        return None
    try:
        prefix, body, mac_b64 = cookie_value.rsplit(".", 2)
        if prefix != "v1":
            return None
        signed = "v1." + body
        expected = hmac.new(app.secret_key, signed.encode("ascii"),
                            hashlib.sha256).digest()
        actual = _b64u_decode(mac_b64)
        if not hmac.compare_digest(expected, actual):
            return None
        payload = json.loads(_b64u_decode(body))
        if int(payload.get("exp", 0)) <= int(time.time()):
            return None
        uid = payload.get("uid")
        return uid if isinstance(uid, str) else None
    except Exception:
        return None


def _issue_admin_session(resp, user_id: str) -> None:
    """Mutate ``resp`` so it sets both cookies on the browser. Called by
    the login handler on success."""
    # request.is_secure isn't reliable behind Caddy — trust the proxy
    # only when the deploy explicitly says so. In dev (HTTP) Secure=False
    # so the cookie still sticks; in prod (HTTPS through Caddy) it's True.
    secure = request.is_secure or request.headers.get("X-Forwarded-Proto") == "https"
    resp.set_cookie(ADMIN_AUTH_COOKIE, _sign_admin_auth(user_id),
                    max_age=ADMIN_SESSION_TTL, httponly=True,
                    secure=secure, samesite="Lax")
    resp.set_cookie(ADMIN_CSRF_COOKIE, secrets.token_urlsafe(32),
                    max_age=ADMIN_SESSION_TTL, httponly=False,
                    secure=secure, samesite="Strict")


def _clear_admin_session(resp) -> None:
    """Clear both cookies. Called by the logout handler."""
    resp.delete_cookie(ADMIN_AUTH_COOKIE)
    resp.delete_cookie(ADMIN_CSRF_COOKIE)


# ---------------------------------------------------------------------------
# htmx plumbing (v1.1.8 foundations — see docs/admin-wire-contract.md)
# ---------------------------------------------------------------------------
# These helpers exist so phase-2+ work can flip pages over to htmx one at a
# time without touching this scaffolding. The intent is that everything here
# survives the eventual Rust/axum port byte-for-byte — no Flask-isms in the
# wire shape. Specifically: redirects to htmx clients go via HX-Redirect
# headers (not 302 body swaps), and user feedback travels as HX-Trigger
# events (not server-session flash queues).


def _is_htmx() -> bool:
    """True when the current request originated from htmx.

    htmx sets HX-Request: true on every fetch it issues. We use this to
    branch between full-page renders (direct browser navigation) and
    fragment renders (in-place swaps)."""
    return request.headers.get("HX-Request") == "true"


def set_hx_trigger(resp, event_name: str, payload=None):
    """Attach an HX-Trigger header so the browser fires a CustomEvent
    after the swap completes. base.html listens for 'toast' / 'setTitle'
    / 'setActiveNav' / 'navigate'. Multiple triggers on one response
    merge into a single JSON header.

    Stateless: no server-side flash queue. The information rides on the
    response, not in a per-session bucket. Trivially portable to axum
    (`resp.headers().insert("HX-Trigger", ...)`)."""
    existing = resp.headers.get("HX-Trigger")
    bag = json.loads(existing) if existing else {}
    bag[event_name] = True if payload is None else payload
    resp.headers["HX-Trigger"] = json.dumps(bag, separators=(",", ":"))
    return resp


def trigger_toast(resp, level: str, msg: str, duration_ms: int = 4000):
    """Emit a toast notification to the browser. Replaces Flask's
    session-backed flash() for htmx-aware code paths.

    level is one of: 'ok' | 'warn' | 'error'.
    """
    return set_hx_trigger(resp, "toast",
                          {"level": level, "msg": msg,
                           "duration_ms": duration_ms})


def set_page_meta(resp, title: str, active_nav: str | None = None):
    """Stamp a fragment response with the page title + active-nav cue.

    Drives the nav-shell (v1.1.11+): after htmx swaps the new content
    into <main id="admin-content">, the browser fires the setTitle and
    setActiveNav events and base.html's listeners update document.title
    and the .active class on the matching nav <a>. Stateless: the
    information rides on the response, not in a session."""
    set_hx_trigger(resp, "setTitle", {"value": title})
    if active_nav is not None:
        set_hx_trigger(resp, "setActiveNav", {"value": active_nav})
    return resp


def hx_redirect(target: str):
    """Build an htmx-aware redirect response. Direct browser requests
    get a normal 302; htmx clients get a 200 with an HX-Redirect header,
    which makes htmx full-window-navigate (rather than swap the login
    page's body into whatever target the original swap was aimed at)."""
    if _is_htmx():
        resp = make_response("", 200)
        resp.headers["HX-Redirect"] = target
        return resp
    return redirect(target)


def render_admin_page(name: str, **ctx):
    """Dual-mode render helper for admin pages.

    Direct browser GET (no HX-Request header): renders the full page,
    which extends base.html — nav, footer, the works.

    htmx GET (HX-Request: true, no HX-Boosted): renders just the page's
    inner content, which the caller will swap into #admin-content.

    The convention: each admin page ships as a pair —
       templates/<name>.html           full page extending base.html
       templates/<name>_content.html   inner content only
    The full-page template MUST itself include the content template so
    there's only one source of truth for the markup.

    Not yet adopted by existing pages — phase 2/3 will migrate them.
    The helper exists now so test suites can assert the contract once
    and not change as pages get converted."""
    if _is_htmx() and not request.headers.get("HX-Boosted"):
        return _no_store(make_response(
            render_template(f"{name}_content.html", **ctx)))
    return render_template(f"{name}.html", **ctx)


def admin_required(view):
    """Gate an admin-only route.

    Auth resolution (v1.1.12+):
      1. Verify the `admin_auth` signed cookie (stateless, port-friendly).
      2. Fall back to the legacy Flask session for mid-upgrade flows.
      3. Neither -> redirect to login (or 401 + HX-Redirect for htmx).

    A liveness check against the users table follows so a deleted /
    demoted user can't ride a still-valid signed cookie past their
    revocation. (This is the only DB read; the signature verifier itself
    is stateless, which is what makes the Rust port cheap.)
    """
    @functools.wraps(view)
    def wrapped(*args, **kwargs):
        uid = _verify_admin_auth(request.cookies.get(ADMIN_AUTH_COOKIE))
        if not uid:
            uid = session.get("admin_user")  # legacy
        if not uid:
            target = url_for("admin_login", next=request.path)
            if _is_htmx():
                resp = make_response("", 401)
                resp.headers["HX-Redirect"] = target
                return resp
            return redirect(target)
        row = get_db().execute(
            "SELECT user_id, display_name, is_admin FROM users WHERE user_id = ?",
            (uid,)
        ).fetchone()
        if not row or not row["is_admin"]:
            session.pop("admin_user", None)
            abort(403, "admin access revoked — sign in again")
        g.admin_user = row
        return view(*args, **kwargs)
    return wrapped


def _actor_identity(body_fallback_account: str | None = None,
                    body_fallback_display: str | None = None) -> tuple[str, str]:
    """Resolve (account, display_name) for an endpoint that needs an actor.

    Authenticated mode (users registered): always returns the bearer-resolved
    identity; the request body's {@code account} field is ignored, so a
    client can no longer impersonate another user just by typing their name.

    Dev mode (no users registered): falls back to the body fields — keeps
    the open-anonymous path working for localhost / first-run testing.
    """
    if g.get("user_id"):
        return g.user_id, g.get("user_display") or g.user_id
    account = body_fallback_account
    if not account:
        abort(400, "account required")
    display = body_fallback_display or account
    return account, display


# ---------------------------------------------------------------------------
# World ACLs (multi-user access control)
# ---------------------------------------------------------------------------
#
# Roles:
#   owner   — granted automatically to the user who creates the world.
#             Can also invite players, and change which mods and Minecraft
#             version the world needs.
#   player  — can acquire the lease, commit, download. Granted by admins
#             from the world detail page.
#
# In dev mode (users table empty) every request is anonymous and ACLs are
# bypassed. As soon as auth is on, world-scoped endpoints require the
# bearer's user to have a role on the world (or be admin).

def _world_role(db: sqlite3.Connection, world_id: str, user_id: str) -> str | None:
    row = db.execute(
        "SELECT role FROM world_acl WHERE world_id = ? AND user_id = ?",
        (world_id, user_id)
    ).fetchone()
    return row["role"] if row else None


def _is_admin(db: sqlite3.Connection, user_id: str) -> bool:
    row = db.execute("SELECT is_admin FROM users WHERE user_id = ?", (user_id,)).fetchone()
    return bool(row and row["is_admin"])


def _require_world_access(world_id: str) -> None:
    """Abort 403 unless the caller has any role on the world (or is admin).
       No-op in dev mode (no users registered)."""
    user = g.get("user_id")
    if not user:
        return  # dev mode
    db = get_db()
    if _is_admin(db, user):
        return
    if _world_role(db, world_id, user) is None:
        abort(403, "no access to this world")


# ---------------------------------------------------------------------------
# API versions
# ---------------------------------------------------------------------------
#
# The mod names the API version it was built for in the X-Shared-World-Api
# header of every request, and the server answers in that version. Mods up to
# 1.2.0 don't send it: they speak version 1. Health reports the range that the
# server speaks, for a mod that is newer than its server.
#
# A change that older mods would notice gets a new version: add it to
# API_VERSIONS, keep the old behaviour for callers below it (see _caller_api),
# and keep a release that speaks the old one in scripts/old-mods, so that CI
# goes on testing that release's mod against this server. Additions that older mods
# ignore, such as a new field or path, don't need one.
#
# Players share a world's files as well as the server, so each world also has
# the lowest API version it can be played with. Only its owner or a server
# admin raises that, and the client must ask: they decide when everyone else
# has to update. It is stored per saved version, in needs_json as "api", so
# restoring an older save also restores who can play it.

# Each version that the server speaks, with the first mod release that did.
API_VERSIONS = {1: "1.0.0", 2: "2.0.0"}
OLDEST_API, NEWEST_API = min(API_VERSIONS), max(API_VERSIONS)

# The versions that a world can need. 2: everyone has to say what their game
# has, so nobody can open the world without the mods it needs.
WORLD_APIS = (1, 2)


def _said_api() -> int | None:
    try:
        return max(1, int(request.headers.get("X-Shared-World-Api", "")))
    except ValueError:
        return None


def _caller_api(game: dict | None = None) -> int:
    """The API version that the mod making this request speaks."""
    # The first release with version 2 didn't name it, but did send its game.
    return _said_api() or (2 if game else 1)


def _api_of(needs_json: str | None) -> int:
    return (json.loads(needs_json).get("api") or 1) if needs_json else 1


def _latest_world_api(caller: int) -> int:
    """The newest version a world can need that both sides know."""
    return max(v for v in WORLD_APIS if v <= max(caller, 1))


def _mod_for(api: int) -> str | None:
    """The mod release a player needs to play a world that needs ``api``."""
    return API_VERSIONS.get(api)


def _abort_if_too_old(api: int, caller: int) -> None:
    if api > NEWEST_API:
        abort(412, "This world was saved with a newer server. Its server needs updating.")
    if caller < api:
        # Mods up to 1.2.0 show this on a single line, after "Failed: server
        # error 412: ", so more than about 40 letters get cut off.
        abort(412, f"Install Shared World {_mod_for(api)} or newer")


def _remember_api(db: sqlite3.Connection, user_id: str | None, api: int) -> None:
    """So that an owner can see who would have to update."""
    if user_id:
        db.execute("UPDATE users SET mod_api = ? WHERE user_id = ? AND mod_api IS NOT ?",
                   (api, user_id, api))


def _players_to_update(db: sqlite3.Connection, world_id: str, api: int) -> list[str]:
    """Players of a world who weren't seen with a mod that speaks ``api``."""
    return [r["name"] for r in db.execute(
        "SELECT COALESCE(u.display_name, u.user_id) AS name "
        "  FROM world_acl a JOIN users u ON u.user_id = a.user_id "
        " WHERE a.world_id = ? AND u.user_id IS NOT ? AND COALESCE(u.mod_api, 0) < ? "
        " ORDER BY name", (world_id, g.get("user_id"), api))]


# ---------------------------------------------------------------------------
# Keeping worlds intact
# ---------------------------------------------------------------------------
#
# Minecraft deletes everything it doesn't know when it opens a world, and
# upgrades a world from an older version for good. Either would then reach
# everyone at the next save. So a player only gets the lease if their game has
# the mods the world needs, in the same Minecraft version. The world's owner
# and server admins may play it with anything, and that is how the needs change.
#
# The client says what it has in the "game" field of an acquire request:
#   {"mods": [...], "data_version": 3955, "version": "1.21.1"}
# "mods" holds only mods that add something to a world, so that missing a
# minimap or a performance mod keeps nobody out. The needs have the same shape,
# plus "extra": the mods that the last player had on top. Missing those is
# allowed, but the next player is warned.
#
# Mods that only speak API version 1 don't send a "game". They are let in until
# the world needs version 2.

def _normalise_game(raw) -> dict | None:
    if not isinstance(raw, dict) or not isinstance(raw.get("mods"), list):
        return None
    data_version = raw.get("data_version")
    if not isinstance(data_version, int) or isinstance(data_version, bool):
        return None
    mods = sorted({m.lower() for m in raw["mods"] if isinstance(m, str) and m})
    return {"mods": mods, "data_version": data_version,
            "version": str(raw.get("version") or "")}


def _world_needs_json(db: sqlite3.Connection, world_id: str) -> str | None:
    row = db.execute(
        "SELECT v.needs_json FROM worlds w JOIN world_versions v "
        "    ON v.world_id = w.world_id AND v.version = w.current_version "
        " WHERE w.world_id = ?", (world_id,)).fetchone()
    return row["needs_json"] if row else None


def _may_change_needs(db: sqlite3.Connection, world_id: str) -> bool:
    user = g.get("user_id")
    return (not user  # dev mode
            or _is_admin(db, user)
            or _world_role(db, world_id, user) == "owner")


def _needs_after_session(db: sqlite3.Connection, world: sqlite3.Row,
                         game: dict | None, resumes: bool, wanted_api: int) -> str | None:
    """What the world will need once this session is saved, as JSON. Aborts if
    the session would damage the world.

    ``resumes`` means that the client only uploads what an earlier session
    left behind. That never gets refused, or the changes would be stuck.
    ``wanted_api`` is the API version that the player wants the world to need
    from now on. It only counts if they may change what the world needs.
    """
    current = _world_needs_json(db, world["world_id"])
    # An earlier session of the same player that wasn't saved.
    unfinished = world["state"] in ("DIRTY", "LEASED")
    before = (world["lease_needs_json"] if unfinished else None) or current
    if resumes and unfinished:
        return before
    if not resumes and not (unfinished and game is None):
        _abort_if_too_old(_api_of(before), _caller_api(game))
    if _may_change_needs(db, world["world_id"]):
        if game is None:
            return before
        return json.dumps({**game, "api": max(_api_of(before), wanted_api)})
    if current is None or resumes:
        return current
    if game is None:
        return before
    needs = json.loads(current)
    if game["data_version"] != needs["data_version"]:
        abort(412, f"This world needs Minecraft {needs['version'] or 'in another version'}. "
                   "Only its owner or a server admin can change that.")
    missing = [m for m in needs["mods"] if m not in game["mods"]]
    if missing:
        abort(412, f"This world needs mods you don't have: {', '.join(missing)}. "
                   "Only its owner or a server admin can play without them.")
    needs.pop("extra", None)
    if extra := sorted(set(game["mods"]) - set(needs["mods"])):
        needs["extra"] = extra
    return json.dumps(needs)


def _require_api_admin() -> None:
    """Abort 403 unless the bearer belongs to an admin.
       No-op in dev mode (no users registered)."""
    user = g.get("user_id")
    if user and not _is_admin(get_db(), user):
        abort(403, "admin access required")


@app.get("/api/health")
def health():
    db = get_db()
    auth_required = _any_users_registered(db)
    # Resolve the caller's identity if they happened to send a bearer, so the
    # client can render "you are alice@server" without a second round-trip.
    # /api/health is exempt from the before_request bearer check, so we
    # repeat a (best-effort, non-failing) lookup here.
    user_id = None
    user_display = None
    if auth_required:
        header = request.headers.get("Authorization", "")
        if header.startswith("Bearer "):
            row = db.execute(
                "SELECT user_id, display_name FROM users WHERE auth_secret_hash = ?",
                (hash_secret(header[7:].strip()),),
            ).fetchone()
            if row:
                user_id = row["user_id"]
                user_display = row["display_name"]
    # Lightweight server snapshot — handy for uptime monitors / dashboards.
    # All queries are O(N_worlds) or cheap aggregates; safe to compute on
    # every /api/health (which is already polled infrequently).
    leased_count = 0
    dirty_count = 0
    last_commit_at = None
    live_bytes = 0
    try:
        for r in db.execute("SELECT state FROM worlds").fetchall():
            if r["state"] == "DIRTY": dirty_count += 1
            elif r["state"] in ("LEASED", "UPLOADING", "COMMITTING"): leased_count += 1
        row = db.execute("SELECT MAX(created_at) AS at FROM world_versions").fetchone()
        if row and row["at"] is not None:
            last_commit_at = row["at"]
        row = db.execute(
            "SELECT COALESCE(SUM(size_bytes), 0) AS b FROM storage_objects"
        ).fetchone()
        if row and row["b"] is not None:
            live_bytes = int(row["b"])
    except sqlite3.Error:
        # Schema not yet initialised (fresh data dir hit before init_db).
        # Surfacing zeroes is fine — better than 500-ing /api/health.
        pass
    return jsonify({
        "ok": True,
        "version": SERVER_VERSION,
        "oldest_api": OLDEST_API,
        "newest_api": NEWEST_API,
        "data_dir": str(DATA_DIR),
        "auth_required": auth_required,
        "user_id": user_id,
        "user_display": user_display,
        # Server-state snapshot. Optional / additive — older mods that
        # don't know about these fields just ignore them.
        "leased_count": leased_count,
        "dirty_count": dirty_count,
        "live_bytes": live_bytes,
        "last_commit_at": last_commit_at,
        # How many uploads or downloads the mod should run at once. Players
        # can override it in the mod config.
        "parallel_transfers": TUNING.parallel_transfers,
    })


# ----- Worlds: list / create / status -----

@app.get("/api/worlds")
def list_worlds():
    db = get_db()
    # Apply lazy transitions before returning state so the SelectWorldScreen
    # badge reflects truth (otherwise a world stuck in LEASED past its
    # expiry would only flip to DIRTY when someone actually tried to
    # acquire/renew/query its status individually).
    for world_id, in db.execute("SELECT world_id FROM worlds").fetchall():
        _lazy_transition(db, world_id)

    # ACL filter: in auth mode, non-admins see only worlds they have a
    # role on. Admins (and dev-mode anonymous callers) see everything.
    user = g.get("user_id")
    user_is_admin = bool(user) and _is_admin(db, user)
    if user and not user_is_admin:
        rows = db.execute(
            "SELECT w.world_id, w.display_name, w.current_version, w.current_manifest_hash, w.state, "
            "       w.lease_owner_display_name, w.lease_expires_at, "
            "       w.recovery_owner_display, w.recovery_started_at, w.dirty_expires_at, "
            "       a.role AS role, v.needs_json "
            "  FROM worlds w "
            "  LEFT JOIN world_versions v "
            "    ON v.world_id = w.world_id AND v.version = w.current_version "
            "  JOIN world_acl a ON a.world_id = w.world_id AND a.user_id = ? "
            " ORDER BY w.display_name", (user,)
        ).fetchall()
    else:
        # Admin (or dev mode) — LEFT JOIN so we still surface the user's role
        # on worlds they happen to own, without filtering anything out.
        rows = db.execute(
            "SELECT w.world_id, w.display_name, w.current_version, w.current_manifest_hash, w.state, "
            "       w.lease_owner_display_name, w.lease_expires_at, "
            "       w.recovery_owner_display, w.recovery_started_at, w.dirty_expires_at, "
            "       a.role AS role, v.needs_json "
            "  FROM worlds w "
            "  LEFT JOIN world_versions v "
            "    ON v.world_id = w.world_id AND v.version = w.current_version "
            "  LEFT JOIN world_acl a ON a.world_id = w.world_id AND a.user_id = ? "
            " ORDER BY w.display_name", (user or "",)
        ).fetchall()

    out = []
    for r in rows:
        d = dict(r)
        d["api"] = _api_of(d.pop("needs_json"))
        d["api_mod"] = _mod_for(d["api"])
        # Mod UI uses this single boolean to decide whether to render the
        # "Invite…" button. Owners + admins can issue invites; dev mode
        # (no authenticated user) lets everyone do so since there's no
        # real identity to ACL against.
        d["can_invite"] = (
            user is None
            or user_is_admin
            or d.get("role") == "owner"
        )
        out.append(d)
    return jsonify({"worlds": out})


@app.post("/api/worlds")
def create_world():
    body = request.get_json(force=True) or {}
    display_name = body.get("display_name")
    if not display_name:
        abort(400, "display_name required")
    # Per-world dirty-state TTL. 0 (the default) keeps DIRTY sticky until
    # the recovery owner resolves it; non-zero auto-expires the dirty
    # state, freeing the world for anyone after that long without recovery.
    try:
        dirty_max = int(body.get("dirty_max_seconds") or 0)
    except (TypeError, ValueError):
        abort(400, "dirty_max_seconds must be an integer")
    if dirty_max < 0:
        abort(400, "dirty_max_seconds must be >= 0")
    world_id = secrets.token_urlsafe(12)
    now = now_seconds()
    db = get_db()
    db.execute(
        "INSERT INTO worlds (world_id, display_name, current_version, current_manifest_hash, "
        "                    state, lease_sequence, dirty_max_seconds, created_at, updated_at) "
        "VALUES (?, ?, 0, '', 'AVAILABLE', 0, ?, ?, ?)",
        (world_id, display_name, dirty_max, now, now),
    )
    # Auto-grant the creator the owner role so they can immediately play
    # the world they just made. In dev mode there's no authenticated user
    # to attach the role to; the world is effectively open.
    creator = g.get("user_id")
    if creator:
        db.execute(
            "INSERT INTO world_acl (world_id, user_id, role, granted_at, granted_by) "
            "VALUES (?, ?, 'owner', ?, ?) "
            "ON CONFLICT(world_id, user_id) DO NOTHING",
            (world_id, creator, now, creator),
        )
    write_audit(db, world_id, creator, "world_created",
                {"display_name": display_name, "dirty_max_seconds": dirty_max,
                 "owner": creator})
    return jsonify({"world_id": world_id, "display_name": display_name,
                    "dirty_max_seconds": dirty_max})


@app.get("/api/worlds/<world_id>/status")
def world_status(world_id: str):
    _require_world_access(world_id)
    db = get_db()
    _lazy_transition(db, world_id)
    row = db.execute("SELECT * FROM worlds WHERE world_id = ?", (world_id,)).fetchone()
    if row is None:
        abort(404)
    payload = dict(row)
    # Surface mod_set as a structured list — the JSON column is an internal
    # storage detail; clients shouldn't have to re-parse a string.
    raw = payload.pop("mod_set_json", None)
    if raw:
        try:
            payload["mod_set"] = json.loads(raw)
        except (TypeError, ValueError):
            payload["mod_set"] = None
    else:
        payload["mod_set"] = None
    payload.pop("lease_needs_json", None)
    needs_json = _world_needs_json(db, world_id)
    needs = json.loads(needs_json) if needs_json else None
    if needs:
        needs.pop("api", None)
    payload["needs"] = needs
    payload["can_change_needs"] = _may_change_needs(db, world_id)
    api, said = _api_of(needs_json), _said_api()
    if said is None and api > 2:
        # A mod that can't tell its player why it can't open the world. With
        # version 2 it may still be one that can, so acquiring decides.
        _abort_if_too_old(api, 1)
    payload["api"] = api
    payload["api_mod"] = _mod_for(api)
    latest = _latest_world_api(said or 1)
    if latest > api and payload["can_change_needs"]:
        payload["api_update"] = latest
        payload["players_to_update"] = _players_to_update(db, world_id, latest)
    # Pinned versions outlive older ones, so they don't count.
    payload["oldest_version"] = db.execute(
        "SELECT MIN(version) FROM world_versions WHERE world_id = ? AND pinned = 0",
        (world_id,)).fetchone()[0]
    return jsonify(payload)


# ----- Invites -----

# Default TTL for an invite code. 5 minutes is short enough that a leaked
# code has a narrow window of attack and long enough that the recipient
# can paste it without rushing.
INVITE_TTL_SECONDS = 300
INVITE_MAX_TTL_SECONDS = 600

# Brute-force defence on redeem. In-memory because the Pi runs a single
# process; a restart resetting the counter is acceptable. Tracks recent
# failure timestamps per actor (user_id when authenticated, remote_addr
# in dev mode) and rejects once the window cap is reached.
_INVITE_FAIL_HISTORY: dict[str, list[int]] = {}
_INVITE_FAIL_LOCK = threading.Lock()
_INVITE_FAIL_WINDOW = 900       # 15 minutes
_INVITE_FAIL_MAX = 5


def _invite_actor_key() -> str:
    uid = g.get("user_id")
    if uid:
        return "u:" + uid
    return "ip:" + (request.remote_addr or "unknown")


def _invite_record_failure(key: str) -> None:
    now = now_seconds()
    with _INVITE_FAIL_LOCK:
        history = _INVITE_FAIL_HISTORY.get(key, [])
        history = [t for t in history if t > now - _INVITE_FAIL_WINDOW]
        history.append(now)
        _INVITE_FAIL_HISTORY[key] = history


def _invite_locked_out(key: str) -> bool:
    now = now_seconds()
    with _INVITE_FAIL_LOCK:
        history = [t for t in _INVITE_FAIL_HISTORY.get(key, []) if t > now - _INVITE_FAIL_WINDOW]
        _INVITE_FAIL_HISTORY[key] = history
    return len(history) >= _INVITE_FAIL_MAX


def _hash_invite_code(code: str) -> str:
    return hashlib.sha256(code.encode("ascii")).hexdigest()


def _generate_unique_invite_code(db: sqlite3.Connection, now: int) -> str:
    """Pick a 5-digit numeric code that doesn't collide with any currently
    active (un-redeemed, un-expired) invite. Tiny code space (100k) so
    collisions are rare in practice; bound retries anyway."""
    for _ in range(50):
        code = f"{secrets.randbelow(100000):05d}"
        h = _hash_invite_code(code)
        row = db.execute(
            "SELECT 1 FROM world_invites "
            " WHERE code_hash = ? AND redeemed_at IS NULL AND expires_at > ?",
            (h, now),
        ).fetchone()
        if row is None:
            return code
    abort(503, "couldn't allocate an invite code; try again")


@app.post("/api/worlds/<world_id>/invites")
def create_invite(world_id: str):
    """Generate a single-use, time-bounded code that grants 'player' role
    on this world to whoever redeems it. Owner / admin only. Issuing a new
    code invalidates the previous active code for the same world."""
    db = get_db()
    world = db.execute(
        "SELECT world_id, display_name FROM worlds WHERE world_id = ?", (world_id,)
    ).fetchone()
    if world is None:
        abort(404)
    user = g.get("user_id")
    # Dev mode (no users registered) leaves anyone able to invite. In auth
    # mode, only owners or admins may generate.
    if user is not None and not _is_admin(db, user) and _world_role(db, world_id, user) != "owner":
        abort(403, "only the owner or an admin can create invites for this world")

    body = request.get_json(silent=True) or {}
    try:
        ttl = int(body.get("ttl_seconds") or INVITE_TTL_SECONDS)
    except (TypeError, ValueError):
        abort(400, "ttl_seconds must be an integer")
    ttl = max(30, min(ttl, INVITE_MAX_TTL_SECONDS))

    now = now_seconds()
    expires = now + ttl
    code = _generate_unique_invite_code(db, now)
    code_hash = _hash_invite_code(code)

    db.execute("BEGIN IMMEDIATE")
    try:
        # Replace any prior active code for this world — keeps the rule
        # "one active invite per world at a time" simple.
        db.execute(
            "DELETE FROM world_invites "
            " WHERE world_id = ? AND redeemed_at IS NULL",
            (world_id,),
        )
        db.execute(
            "INSERT INTO world_invites (code_hash, world_id, created_by, "
            "                           created_at, expires_at) "
            "VALUES (?, ?, ?, ?, ?)",
            (code_hash, world_id, user or "(dev)", now, expires),
        )
        write_audit(db, world_id, user, "invite_created",
                    {"expires_at": expires, "ttl_seconds": ttl})
        db.execute("COMMIT")
    except Exception:
        db.execute("ROLLBACK")
        raise

    return jsonify({"code": code, "expires_at": expires})


@app.post("/api/invites/redeem")
def redeem_invite():
    """Add the caller as 'player' on the world the code points at. Single
    use; the code is consumed on success. Excessive failures rate-limit
    the caller for 15 minutes."""
    actor_key = _invite_actor_key()
    if _invite_locked_out(actor_key):
        abort(429, "too many failed redeem attempts; try again later")

    body = request.get_json(force=True) or {}
    code = (body.get("code") or "").strip()
    if not code.isdigit() or len(code) != 5:
        _invite_record_failure(actor_key)
        abort(400, "code must be a 5-digit number")

    db = get_db()
    code_hash = _hash_invite_code(code)
    now = now_seconds()
    user = g.get("user_id")
    display = g.get("user_display") or user

    db.execute("BEGIN IMMEDIATE")
    try:
        row = db.execute(
            "SELECT world_id, created_by, expires_at, redeemed_at FROM world_invites "
            " WHERE code_hash = ?", (code_hash,)
        ).fetchone()
        bad_code = (row is None
                    or row["redeemed_at"] is not None
                    or row["expires_at"] <= now)
        world = None
        if not bad_code:
            world = db.execute(
                "SELECT display_name FROM worlds WHERE world_id = ?", (row["world_id"],)
            ).fetchone()
            if world is None:
                bad_code = True
        if bad_code:
            _invite_record_failure(actor_key)
            abort(404, "code not valid")
        world_id = row["world_id"]

        # The owner trying to redeem their own code is almost certainly a
        # misclick. Return a clear error instead of silently no-op'ing.
        existing_role = _world_role(db, world_id, user) if user else None
        if existing_role == "owner":
            abort(409, "you already own this world")

        if user and existing_role is None:
            db.execute(
                "INSERT INTO world_acl (world_id, user_id, role, granted_at, granted_by) "
                "VALUES (?, ?, 'player', ?, ?)",
                (world_id, user, now, row["created_by"]),
            )
        db.execute(
            "UPDATE world_invites SET redeemed_at = ?, redeemed_by = ? WHERE code_hash = ?",
            (now, user or "(dev)", code_hash),
        )
        write_audit(db, world_id, user, "invite_redeemed",
                    {"redeemed_by_display": display})
        db.execute("COMMIT")
    except Exception:
        db.execute("ROLLBACK")
        raise

    return jsonify({"world_id": world_id, "display_name": world["display_name"]})


# ----- Lease (spec §1.6, §1.7) -----

@app.post("/api/worlds/<world_id>/lease/acquire")
def lease_acquire(world_id: str):
    _require_world_access(world_id)
    body = request.get_json(force=True) or {}
    # Identity comes from the bearer when authenticated, otherwise from the
    # body for the (legacy) dev-mode anonymous path.
    account, display_name = _actor_identity(body.get("account"), body.get("display_name"))
    base_version = body.get("base_version")
    confirms = bool(body.get("confirms"))
    requested_at = body.get("requested_at_ms")
    if not isinstance(requested_at, int):
        requested_at = None
    game = _normalise_game(body.get("game"))
    resumes = bool(body.get("resumes"))
    wanted_api = body.get("world_api")
    wanted_api = _latest_world_api(wanted_api) if isinstance(wanted_api, int) else 1

    # Lease contract: client declares cadence, server clamps to sane bounds.
    # The server stops caring about a global LEASE_DURATION_SECONDS; each
    # lease carries its own expiry policy. agreed_lease_seconds is what
    # renew uses, so a client that promised "60s heartbeats" gets a lease
    # window that tolerates roughly one missed ping.
    try:
        heartbeat = int(body.get("heartbeat_interval_seconds") or 45)
    except (TypeError, ValueError):
        abort(400, "heartbeat_interval_seconds must be an integer")
    heartbeat = max(10, min(heartbeat, 600))
    try:
        lease_secs = int(body.get("lease_seconds") or heartbeat * 4)
    except (TypeError, ValueError):
        abort(400, "lease_seconds must be an integer")
    lease_secs = max(heartbeat, min(lease_secs, heartbeat * 10))

    token = secrets.token_urlsafe(32)
    now = now_seconds()
    expires = now + lease_secs

    db = get_db()
    _lazy_transition(db, world_id)
    db.execute("BEGIN IMMEDIATE")
    try:
        world = db.execute(
            "SELECT * FROM worlds WHERE world_id = ?", (world_id,)
        ).fetchone()
        if world is None:
            abort(404)

        # DIRTY: foreign accounts get 423 Locked with the owner's display
        # name so the UI can render "Sam has unsaved changes — locked
        # pending recovery." The recovery owner falls through into the
        # acquire UPDATE, which clears recovery_* and grants a fresh lease.
        if world["state"] == "DIRTY" and world["recovery_owner_account"] != account:
            db.execute("ROLLBACK")
            response = jsonify({
                "reason": "recovery_pending",
                "owner_display": world["recovery_owner_display"],
                "recovery_started_at": world["recovery_started_at"],
            })
            response.status_code = 423
            return response

        # Somebody saved a version after this client last looked. Anything
        # played on top of the older one could never be saved, so say so now.
        if base_version is not None and base_version != world["current_version"]:
            abort(409, f"base_version {base_version} != current {world['current_version']}")

        # A request that was overtaken by a later one from the same player.
        # Granting it would end the session they have open.
        if (world["state"] == "LEASED" and world["lease_owner_account"] == account
                and requested_at is not None
                and requested_at < (world["lease_requested_at"] or 0)):
            abort(409, "a later request already has the lease")

        needs_json = None
        # Otherwise the UPDATE below refuses, for a better reason.
        if world["state"] != "LEASED" or world["lease_owner_account"] == account:
            needs_json = _needs_after_session(db, world, game, resumes, wanted_api)
            _remember_api(db, g.get("user_id"), _caller_api(game))

        # Spec §1.6 atomic acquire, extended for the DIRTY+sameAccount case.
        # Allowed when:
        #   (a) world is AVAILABLE — normal case
        #   (b) world is DIRTY and the requester owns the recovery — same
        #       player coming back to resume their unsaved changes
        #   (c) world is LEASED and the requester already holds the lease —
        #       same-player reconnect (token rotates, lease_sequence bumps)
        # The lazy transition above already converted expired LEASED→DIRTY,
        # so we no longer need an "OR lease_expires_at < now" branch here.
        # UPLOADING/COMMITTING are intentionally excluded — those are
        # in-flight commit states and shouldn't be interrupted.
        #
        # An autosave still there in case (a) is from an earlier session that
        # was released or discarded. Drop it, or it could later be promoted as
        # this player's unsaved work.
        #
        # lease_unconfirmed is only set in case (a). In the others there may be
        # unsaved changes from before, whether or not this session ever starts.
        cur = db.execute(
            """
            UPDATE worlds
               SET state = 'LEASED',
                   lease_owner_account = ?,
                   lease_owner_display_name = ?,
                   lease_token_hash = ?,
                   lease_sequence = lease_sequence + 1,
                   lease_expires_at = ?,
                   agreed_heartbeat_seconds = ?,
                   agreed_lease_seconds = ?,
                   lease_requested_at = ?,
                   lease_needs_json = ?,
                   lease_unconfirmed = CASE WHEN state = 'AVAILABLE' THEN ?
                                            ELSE lease_unconfirmed END,
                   recovery_owner_account = NULL,
                   recovery_owner_display = NULL,
                   recovery_started_at = NULL,
                   dirty_expires_at = NULL,
                   checkpoint_manifest_hash = CASE WHEN state = 'AVAILABLE' THEN NULL
                                                   ELSE checkpoint_manifest_hash END,
                   checkpoint_at = CASE WHEN state = 'AVAILABLE' THEN NULL
                                        ELSE checkpoint_at END,
                   checkpoint_by = CASE WHEN state = 'AVAILABLE' THEN NULL
                                        ELSE checkpoint_by END,
                   updated_at = ?
             WHERE world_id = ?
               AND (state = 'AVAILABLE'
                    OR (state = 'DIRTY' AND recovery_owner_account = ?)
                    OR (state = 'LEASED' AND lease_owner_account = ?))
            """,
            (account, display_name, hash_token(token), expires,
             heartbeat, lease_secs, requested_at, needs_json, confirms, now, world_id, account, account),
        )
        if cur.rowcount != 1:
            abort(409, "world is not available")
        recovery = (world["state"] == "DIRTY")
        write_audit(db, world_id, account, "lease_acquired",
                    {"expires_at": expires, "base_version": base_version,
                     "heartbeat": heartbeat, "lease_seconds": lease_secs,
                     "recovery": recovery})
        db.execute("COMMIT")
    except Exception:
        # abort() above raises an HTTPException which lands here; rollback
        # the open BEGIN IMMEDIATE exactly once and re-raise so Flask's
        # error handler returns the right status code.
        db.execute("ROLLBACK")
        raise

    return jsonify({
        "world_id": world_id,
        "lease_token": token,
        "lease_expires_at": expires,
        "heartbeat_interval_seconds": heartbeat,
        "lease_seconds": lease_secs,
        "recovery": recovery,
        # Manifest hash of the current version. The mod uses this to diff
        # its local cache against the server's golden state and upload only
        # missing objects. Empty string when the world has no commits yet.
        "base_manifest_hash": world["current_manifest_hash"] or None,
    })


@app.post("/api/worlds/<world_id>/lease/renew")
def lease_renew(world_id: str):
    body = request.get_json(force=True) or {}
    token = body.get("lease_token") or request.headers.get("X-Lease-Token")
    if not token:
        abort(400, "lease_token required")
    db = get_db()
    _lazy_transition(db, world_id)
    now = now_seconds()
    # Use the lease contract recorded at acquire time.
    row = db.execute(
        "SELECT agreed_lease_seconds FROM worlds WHERE world_id = ?", (world_id,)
    ).fetchone()
    if row is None or not row["agreed_lease_seconds"]:
        abort(409, "lease no longer valid")
    lease_secs = row["agreed_lease_seconds"]
    expires = now + lease_secs
    cur = db.execute(
        "UPDATE worlds SET lease_expires_at = ?, lease_unconfirmed = 0, updated_at = ? "
        " WHERE world_id = ? AND lease_token_hash = ? AND lease_expires_at > ?",
        (expires, now, world_id, hash_token(token), now),
    )
    if cur.rowcount != 1:
        abort(409, "lease no longer valid")
    return jsonify({"lease_expires_at": expires})


@app.post("/api/worlds/<world_id>/lease/release")
def lease_release(world_id: str):
    """Explicit release without commit (e.g. nothing changed).

    With ``delete_if_empty``, a world that never got a first version is
    deleted instead. A failed first share uses it, so that trying again doesn't
    leave an empty world behind each time.
    """
    body = request.get_json(force=True) or {}
    token = body.get("lease_token") or request.headers.get("X-Lease-Token")
    if not token:
        abort(400, "lease_token required")
    db = get_db()
    if body.get("delete_if_empty") and _delete_empty_worlds(
            db, "world_id = ? AND lease_token_hash = ?", (world_id, hash_token(token))):
        return jsonify({"ok": True, "deleted": True})
    cur = db.execute(
        "UPDATE worlds "
        "   SET state = 'AVAILABLE', lease_owner_account = NULL, "
        "       lease_owner_display_name = NULL, lease_token_hash = NULL, "
        "       lease_expires_at = NULL, "
        "       agreed_heartbeat_seconds = NULL, agreed_lease_seconds = NULL, "
        "       updated_at = ? "
        " WHERE world_id = ? AND lease_token_hash = ?",
        (now_seconds(), world_id, hash_token(token)),
    )
    if cur.rowcount != 1:
        abort(409, "lease no longer valid")
    write_audit(db, world_id, None, "lease_released_explicit")
    return jsonify({"ok": True})


# An empty world this old was left behind by a share that never finished.
_EMPTY_WORLD_MAX_AGE_SECONDS = 7 * 24 * 3600


def _delete_empty_worlds(db: sqlite3.Connection, where: str, params: tuple) -> int:
    """Delete the matching worlds that never got a version or an autosave.
    Returns how many."""
    empty = (f"{where} AND current_version = 0 AND checkpoint_manifest_hash IS NULL "
             "AND NOT EXISTS (SELECT 1 FROM world_versions v WHERE v.world_id = worlds.world_id)")
    db.execute("BEGIN IMMEDIATE")
    try:
        rows = db.execute(
            f"SELECT world_id, display_name FROM worlds WHERE {empty}", params).fetchall()
        for r in rows:
            for table in ("world_acl", "world_invites", "worlds"):
                db.execute(f"DELETE FROM {table} WHERE world_id = ?", (r["world_id"],))
            write_audit(db, None, None, "empty_world_deleted",
                        {"world_id": r["world_id"], "display_name": r["display_name"]})
        db.execute("COMMIT")
    except Exception:
        db.execute("ROLLBACK")
        raise
    return len(rows)


def _delete_abandoned_shares(db: sqlite3.Connection) -> None:
    removed = _delete_empty_worlds(
        db, "COALESCE(lease_expires_at, 0) < ? AND updated_at < ?",
        (now_seconds(), now_seconds() - _EMPTY_WORLD_MAX_AGE_SECONDS))
    if removed:
        logging.info("deleted %d empty world(s) left by unfinished shares", removed)


@app.post("/api/worlds/<world_id>/recovery/discard")
def recovery_discard(world_id: str):
    """Same-account-only escape hatch for the DIRTY state.

    The client calls this after the user picked "discard local" or "save
    private copy" in the recovery dialog. The server has no business
    deciding what the client does with its local files — its job is just
    to mark the world AVAILABLE again so any account can resume play. The
    commit path is unchanged: resume-upload flows through the normal
    acquire → upload → commit pipeline (the same account re-acquires the
    DIRTY world via /lease/acquire and gets a recovery lease).
    """
    body = request.get_json(force=True) or {}
    account, _ = _actor_identity(body.get("account"))
    db = get_db()
    _lazy_transition(db, world_id)
    cur = db.execute(
        "UPDATE worlds "
        "   SET state='AVAILABLE', "
        "       recovery_owner_account = NULL, "
        "       recovery_owner_display = NULL, "
        "       recovery_started_at = NULL, "
        "       dirty_expires_at = NULL, "
        "       checkpoint_manifest_hash = NULL, "
        "       checkpoint_at = NULL, "
        "       checkpoint_by = NULL, "
        "       updated_at = ? "
        " WHERE world_id = ? AND state='DIRTY' AND recovery_owner_account = ?",
        (now_seconds(), world_id, account),
    )
    if cur.rowcount != 1:
        abort(409, "no dirty recovery owned by this account")
    write_audit(db, world_id, account, "recovery_discarded")
    return jsonify({"ok": True})


# ---------------------------------------------------------------------------
# Content-addressed objects + manifests + commit
#
# Upload flow:
#   1. POST /api/objects/missing — client asks which hashes are absent.
#   2. PUT  /api/objects/<hash>  — client streams each missing object.
#   3. POST /api/manifests       — client uploads the manifest JSON, or only
#      what changed in it since an earlier one (/api/manifests/_changes).
#   4. POST /api/worlds/<id>/commit — server atomically bumps version
#      and clears the lease in the same DB transaction.
# Download flow:
#   1. GET  /api/manifests/<hash> — fetch the target manifest.
#   2. GET  /api/objects/<hash>   — fetch any objects the client lacks.
# ---------------------------------------------------------------------------


@app.post("/api/objects/missing")
def objects_missing():
    """Client tells us a candidate hash set; we return the subset we don't
    have yet. Cheap query — used as the first round-trip of an incremental
    upload so the client knows what to PUT."""
    body = request.get_json(force=True) or {}
    hashes = body.get("hashes") or []
    if not isinstance(hashes, list):
        abort(400, "hashes must be an array")
    if len(hashes) > 100_000:
        abort(413, "too many hashes in one batch")
    bad = [h for h in hashes if not _valid_hash(h)]
    if bad:
        abort(400, f"invalid hash: {bad[0]}")
    db = get_db()
    # Fastest path on the Pi: ONE query, one set, no temp tables, no
    # per-row stat() syscalls. Previously we inserted 25k rows into a
    # temp table and joined (slow on small SD cards even in a tx), then
    # stat()'d each present hash on disk. The stat() loop alone cost
    # ~10 s on a chunk-aware manifest. Now: pull the full set of
    # known-stored hashes once and ask Python.
    #
    # The "row exists ⇒ file exists" invariant is maintained by every
    # writer in this module: PUT and _batch os.replace() the file
    # BEFORE the INSERT, and GC unlink()s the file BEFORE the DELETE.
    # Manual filesystem damage (someone rm'd objects/) would defeat
    # this but it's an exceptional state — the next /commit's
    # manifest.objects_check would catch it and the client would retry.
    _t = time.perf_counter()
    all_present = _all_object_hashes(db)
    profiler.note("missing.lookup", (time.perf_counter() - _t) * 1000.0)
    return jsonify({"missing": [h for h in hashes if h not in all_present]})


def _publish_object(tmp: Path, dest: Path) -> None:
    """Move a fully written, hash-checked object into place."""
    if TUNING.safe_writes and not hasattr(os, "sync"):
        # Windows has no os.sync() for post_manifest to call, so flush each
        # file here instead.
        with open(tmp, "rb+") as f:
            os.fsync(f.fileno())
    try:
        os.replace(tmp, dest)
    except PermissionError:
        # Windows refuses to replace a file another request is reading. Same
        # hash means same bytes, so the existing copy is just as good.
        if not dest.exists():
            raise
        tmp.unlink(missing_ok=True)


@app.put("/api/objects/<hash_hex>")
def put_object(hash_hex: str):
    """Streaming upload of a single content-addressed object. Server hashes
    the body as it arrives — body that doesn't match the URL hash is
    rejected with 409 and the temp file is unlinked.

    Idempotent: if the object is already stored, the body is drained and
    200 is returned without rewriting the file. This means a retry after
    a flaky network is always safe.
    """
    if not _valid_hash(hash_hex):
        abort(400, "invalid hash")
    db = get_db()
    existing = db.execute(
        "SELECT size_bytes FROM storage_objects WHERE sha256 = ?", (hash_hex,)
    ).fetchone()
    if existing is not None and _object_path(hash_hex).exists():
        # Already have it AND the file is on disk. Drain the body so the
        # client's send completes cleanly, but don't rewrite the file.
        # The on-disk check is load-bearing: a row without a file (from
        # someone manually wiping objects/ or a partial restore) would
        # otherwise silently no-op the upload and the next /commit would
        # store a manifest referencing missing bytes.
        while request.stream.read(UPLOAD_CHUNK_BYTES):
            pass
        return jsonify({"ok": True, "stored": False, "size_bytes": existing["size_bytes"]})
    if existing is not None:
        logging.warning("storage_objects row for %s exists but file is missing; "
                        "accepting re-upload to heal", hash_hex)
        db.execute("DELETE FROM storage_objects WHERE sha256 = ?", (hash_hex,))

    dest = _object_path(hash_hex)
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_name(f"{hash_hex}.tmp.{secrets.token_hex(6)}")

    digest = hashlib.sha256()
    written = 0
    try:
        _t_obj_write = time.perf_counter()
        with open(tmp, "wb") as out:
            while True:
                chunk = request.stream.read(UPLOAD_CHUNK_BYTES)
                if not chunk:
                    break
                written += len(chunk)
                if written > MAX_OBJECT_BYTES:
                    # Read the rest, or the client sees a dropped connection
                    # instead of this answer.
                    while request.stream.read(UPLOAD_CHUNK_BYTES):
                        pass
                    abort(413, f"this server accepts files up to "
                               f"{MAX_OBJECT_BYTES // (1024 * 1024)} MB")
                digest.update(chunk)
                out.write(chunk)
        profiler.note("object.stream_write", (time.perf_counter() - _t_obj_write) * 1000.0)
        actual = digest.hexdigest()
        if actual != hash_hex:
            tmp.unlink(missing_ok=True)
            abort(409, f"hash mismatch: body is {actual[:16]}…, url says {hash_hex[:16]}…")
        # Atomic publish. On Windows os.replace overwrites a same-name file,
        # which could happen if a concurrent request stored the object
        # between our DB check and now — content-addressed, so the bytes
        # are identical and overwriting is harmless.
        _publish_object(tmp, dest)
        try:
            db.execute(
                "INSERT INTO storage_objects (sha256, size_bytes, ref_count, path, created_at) "
                "VALUES (?, ?, 0, ?, ?) "
                "ON CONFLICT(sha256) DO NOTHING",
                (hash_hex, written, str(dest.relative_to(DATA_DIR)).replace("\\", "/"), now_seconds()),
            )
            _object_hashes_add(hash_hex)
        except sqlite3.Error as e:
            if _is_disk_full(e):
                dest.unlink(missing_ok=True)
                raise
            # File is on disk and content-addressed; row insert failure is
            # recoverable later. Log and continue.
            logging.warning("storage_objects insert failed for %s: %s", hash_hex, e)
        return jsonify({"ok": True, "stored": True, "size_bytes": written})
    except Exception:
        tmp.unlink(missing_ok=True)
        raise


# Storing a batch is thousands of tiny file operations. Python runs those
# slower, not faster, when several threads do them at once (measured: 2.5x
# slower with four), so batches take turns. Everything else runs alongside.
_BATCH_LOCK = threading.Lock()


@app.post("/api/objects/_batch")
def put_objects_batch():
    """Bundle of object uploads in a single request body. Saves HTTP-level
    round-trip overhead on first-shares and other many-small-object cases.

    Wire format (raw binary stream):
        repeated frames {
            32 bytes  raw sha256
            8 bytes   uint64 big-endian payload length
            N bytes   payload
        }
        EOF terminates the stream.

    Server reads frames sequentially, verifies each hash, stores each as
    if it had been a single ``PUT /api/objects/<hash>``. Response is a
    JSON list of ``{hash, stored, size_bytes}`` in input order, plus
    ``error`` on the first frame that failed (subsequent frames are
    discarded — bail-fast).
    """
    db = get_db()
    # Rows go in as one transaction after every file is in place. One
    # transaction means one disk flush instead of one per object, and keeping
    # it out of the read loop means other requests aren't locked out of the
    # database while this upload is stored.
    new_rows: list[tuple] = []
    _t = time.perf_counter()
    try:
        with _BATCH_LOCK:
            results, total_read = _read_batch(db, request.stream, new_rows)
    except Exception:
        # Record what did arrive. GC only knows about objects with a row, so
        # without one these files would stay on disk forever.
        try:
            _record_objects(db, new_rows)
        except sqlite3.Error as e:
            logging.warning("could not record %d objects of a failed batch: %s",
                            len(new_rows), e)
        raise
    profiler.note("batch.read_and_store", (time.perf_counter() - _t) * 1000.0)
    _t = time.perf_counter()
    _record_objects(db, new_rows)
    profiler.note("batch.db_commit", (time.perf_counter() - _t) * 1000.0)
    profiler.note(f"batch.frames={len(results)}_stored={len(new_rows)}"
                  f"_dedup={len(results) - len(new_rows)}", 0.0)
    return jsonify({"results": results, "bytes_received": total_read})


def _record_objects(db: sqlite3.Connection, rows: list[tuple]) -> None:
    """Index objects whose files are in place."""
    if not rows:
        return
    db.execute("BEGIN IMMEDIATE")
    try:
        db.executemany(
            "INSERT INTO storage_objects (sha256, size_bytes, ref_count, path, created_at) "
            "VALUES (?, ?, 0, ?, ?) "
            "ON CONFLICT(sha256) DO UPDATE SET created_at = excluded.created_at",
            rows)
        db.execute("COMMIT")
    except Exception:
        db.execute("ROLLBACK")
        raise
    for row in rows:
        _object_hashes_add(row[0])


def _read_batch(db: sqlite3.Connection, stream, new_rows: list[tuple]) -> tuple[list[dict], int]:
    """Store every frame of a batch. Returns the per-object results and the
    bytes read, and adds a storage_objects row to ``new_rows`` for each new
    file, also if a later frame fails."""
    import struct
    results = []
    total_read = 0
    seen: set[str] = set()
    while True:
        header = b""
        while len(header) < 40:
            chunk = stream.read(40 - len(header))
            if not chunk:
                break
            header += chunk
        if not header:
            break  # clean EOF between frames
        if len(header) < 40:
            abort(400, "truncated batch frame header")
        hash_raw = header[:32]
        (length,) = struct.unpack(">Q", header[32:40])
        hash_hex = hash_raw.hex()
        if length > MAX_OBJECT_BYTES:
            abort(400, f"frame for {hash_hex[:8]}… exceeds MAX_OBJECT_BYTES")
        total_read += 40

        existing = db.execute(
            "SELECT size_bytes FROM storage_objects WHERE sha256 = ?", (hash_hex,)
        ).fetchone()
        if hash_hex in seen or (existing is not None and _object_path(hash_hex).exists()):
            # Drain this frame's bytes so the next frame header is at
            # the right offset, but don't re-store.
            remaining = length
            while remaining > 0:
                chunk = stream.read(min(UPLOAD_CHUNK_BYTES, remaining))
                if not chunk:
                    abort(400, "truncated batch frame body")
                remaining -= len(chunk)
            total_read += length
            results.append({"hash": hash_hex, "stored": False,
                            "size_bytes": length})
            continue
        if existing is not None:
            logging.warning("storage_objects row for %s exists but file is missing; "
                            "accepting batch re-upload to heal", hash_hex)

        dest = _object_path(hash_hex)
        dest.parent.mkdir(parents=True, exist_ok=True)
        tmp = dest.with_name(f"{hash_hex}.tmp.{secrets.token_hex(6)}")
        digest = hashlib.sha256()
        written = 0
        try:
            with open(tmp, "wb") as out:
                remaining = length
                while remaining > 0:
                    chunk = stream.read(min(UPLOAD_CHUNK_BYTES, remaining))
                    if not chunk:
                        abort(400, "truncated batch frame body")
                    out.write(chunk)
                    digest.update(chunk)
                    written += len(chunk)
                    remaining -= len(chunk)
            total_read += length
            actual = digest.hexdigest()
            if actual != hash_hex:
                tmp.unlink(missing_ok=True)
                abort(409, f"hash mismatch in batch frame: body is {actual[:16]}…, "
                            f"header says {hash_hex[:16]}…")
            _publish_object(tmp, dest)
            new_rows.append((hash_hex, written,
                             str(dest.relative_to(DATA_DIR)).replace("\\", "/"),
                             now_seconds()))
            seen.add(hash_hex)
            results.append({"hash": hash_hex, "stored": True, "size_bytes": written})
        except Exception:
            tmp.unlink(missing_ok=True)
            raise
    return results, total_read


@app.get("/api/objects/<hash_hex>")
def get_object(hash_hex: str):
    """Download a single object by hash. No lease required — content is
    public to authenticated users (or all clients in dev mode)."""
    if not _valid_hash(hash_hex):
        abort(400, "invalid hash")
    path = _object_path(hash_hex)
    if not path.exists():
        abort(404)
    return send_file(path, mimetype="application/octet-stream",
                     as_attachment=False, download_name=hash_hex)


@app.post("/api/objects/_fetch")
def fetch_objects_batch():
    """Bundle of object downloads in a single streaming response.
    Symmetric with POST /api/objects/_batch on the upload side: lets a
    client pull hundreds of objects per HTTP round-trip instead of
    paying the per-request Flask/auth/middleware overhead (~38 ms p50
    on the Pi) for every single chunk.

    Wire format:
        request body  : JSON {"hashes": ["abc…", "def…", …]}
        response body : raw binary stream of frames {
                            32 bytes  sha256 (raw)
                            8 bytes   uint64 big-endian payload length
                            N bytes   payload
                        }

    A missing object is signalled as a zero-length frame (same hash,
    length=0, no payload). The client should fall back to per-object
    GET on those — they're almost certainly a transient mismatch with
    a GC that ran between the manifest fetch and this call.

    Per-batch limits are client-side; this handler accepts up to 1000
    hashes per request as a safety stop.
    """
    body = request.get_json(force=True) or {}
    hashes = body.get("hashes") or []
    if not isinstance(hashes, list):
        abort(400, "hashes must be an array")
    if len(hashes) > 1000:
        abort(413, "too many hashes in one batch (max 1000)")
    # Validate up front so an early-streaming error doesn't leave a
    # partial response (clients can't distinguish "I got a partial
    # stream because the server bailed" from "I got my hashes back").
    for h in hashes:
        if not isinstance(h, str) or not _valid_hash(h):
            abort(400, f"invalid hash: {h!r}")

    def generate():
        import struct
        served = 0
        missing = 0
        total_bytes = 0
        t0 = time.perf_counter()
        for h in hashes:
            raw_h = bytes.fromhex(h)
            path = _object_path(h)
            try:
                with open(path, "rb") as f:
                    data = f.read()
            except (FileNotFoundError, OSError) as e:
                if not isinstance(e, FileNotFoundError):
                    logging.warning("fetch: read %s failed: %s", h, e)
                # Zero-length frame = "I don't have this". Client falls
                # back to per-object GET (which will also 404 if the
                # object is genuinely gone — letting the error surface
                # cleanly there).
                yield raw_h + struct.pack(">Q", 0)
                missing += 1
                continue
            yield raw_h + struct.pack(">Q", len(data)) + data
            served += 1
            total_bytes += len(data)
        profiler.note("fetch.stream", (time.perf_counter() - t0) * 1000.0)
        profiler.note(f"fetch.served={served}_missing={missing}_bytes={total_bytes}", 0.0)

    # direct_passthrough=True keeps Flask out of the response body — no
    # buffering, no chunked-encoding re-wrap. Caddy proxies it straight
    # to the client.
    return Response(generate(), mimetype="application/octet-stream",
                    direct_passthrough=True)


def _abort_if_objects_missing(db: sqlite3.Connection, hashes) -> None:
    """409 unless every object a manifest refers to is stored."""
    _t = time.perf_counter()
    present = _all_object_hashes(db)
    missing = [h for h in hashes if h not in present]
    profiler.note("manifest.objects_check", (time.perf_counter() - _t) * 1000.0)
    if missing:
        abort(409, f"manifest references {len(missing)} missing object(s), "
                   f"first: {missing[0][:16]}…")


@app.post("/api/manifests")
def post_manifest():
    """Accept a canonical-JSON manifest body. Hash it, verify every
    referenced object is already stored, persist to disk + index row.
    Returns the manifest hash so the client can use it in commit.

    Idempotent: re-posting a manifest that already exists returns the same
    hash without rewriting the file.
    """
    return _store_manifest(_read_manifest_body())


@app.post("/api/manifests/_changes")
def post_manifest_changes():
    """Store a manifest from how it differs from one that is already stored.
    Most of a manifest is the same from one save to the next, and it lists
    every chunk in the world.

    Body: {"base": hash, "hash": hash of the result, "entries": [...],
    "removed": [paths]}. An entry has the same shape as in a manifest and
    replaces the one with its path, except that a region entry lists only new
    or changed chunks, plus "gone": the slots (z * 32 + x) that are now empty.

    The result must have the promised hash, so it is exactly what the client
    would have sent in full. On any refusal the client does send it in full.
    """
    body = _read_manifest_body()
    try:
        changes = json.loads(body)
        base_hash, wanted_hash = changes["base"], changes["hash"]
    except (ValueError, KeyError, TypeError) as e:
        abort(400, f"changes not valid: {e!r}")
    if not _valid_hash(base_hash) or not _valid_hash(wanted_hash):
        abort(400, "invalid hash")
    try:
        base_raw = _manifest_path(base_hash).read_bytes()
    except OSError:
        abort(409, "the base manifest is not stored")
    if hashlib.sha256(base_raw).hexdigest() != base_hash:
        abort(409, "the base manifest is damaged")
    try:
        raw = _apply_manifest_changes(base_raw, changes)
    except (ValueError, KeyError, TypeError, AttributeError) as e:
        abort(400, f"changes not valid: {e!r}")
    if hashlib.sha256(raw).hexdigest() != wanted_hash:
        abort(409, "the changes don't give the promised manifest")
    return _store_manifest(raw)


def _apply_manifest_changes(base_raw: bytes, changes: dict) -> bytes:
    """The canonical JSON that {@code changes} turn a stored manifest into."""
    doc = _orjson.loads(base_raw) if _orjson is not None else json.loads(base_raw)
    entries = {e["path"]: e for e in doc["entries"]}
    for path in changes["removed"]:
        entries.pop(path, None)
    for change in changes["entries"]:
        path = change["path"]
        if change.get("kind") == "region":
            old = entries.get(path, {})
            chunks = {c["z"] * 32 + c["x"]: c for c in old.get("chunks", [])}
            for slot in change["gone"]:
                chunks.pop(slot, None)
            for c in change["chunks"]:
                chunks[c["z"] * 32 + c["x"]] = {k: c[k] for k in ("x", "z", "h", "s", "t")}
            change = {"path": path, "kind": "region", "size": change["size"],
                      "chunks": [chunks[slot] for slot in sorted(chunks)]}
        else:
            change = {k: change[k] for k in ("path", "hash", "size")}
        entries[path] = change
    doc["entries"] = [entries[path] for path in sorted(entries)]
    if _orjson is not None:
        return _orjson.dumps(doc)
    return json.dumps(doc, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


def _read_manifest_body() -> bytes:
    """The request body, unzipped if the client zipped it."""
    raw = request.get_data(cache=False, as_text=False)
    if not raw:
        abort(400, "empty body")
    # Bodies on the wire are capped at 16 MiB; chunk-aware manifests are
    # gzipped by the client when above ~4 KiB, so the decompressed JSON can
    # be substantially larger. Cap decompressed at 64 MiB.
    if len(raw) > 16 * 1024 * 1024:
        abort(413, "manifest too large")
    if request.headers.get("Content-Encoding", "").lower() == "gzip":
        try:
            import gzip as _gzip
            raw = _gzip.decompress(raw)
        except Exception as exc:
            abort(400, f"gzip decode failed: {exc}")
        if len(raw) > 64 * 1024 * 1024:
            abort(413, "manifest too large after gzip decode")
    return raw


def _store_manifest(raw: bytes):
    """Validate and store a manifest's canonical JSON, and answer the request."""
    h = hashlib.sha256(raw).hexdigest()
    # Short-circuit: manifests are content-addressed and idempotent, so
    # if this hash is already on disk + indexed there's nothing to do.
    # Saves the full validate + objects_check + db_insert pipeline
    # (~3s on a chunk-aware manifest) on retries, replays, and the
    # rare case where the world genuinely produced an identical hash.
    db = get_db()
    with _STORE_LOCK:
        existing = db.execute(
            "SELECT size_bytes, entry_count FROM manifests WHERE hash = ?", (h,)
        ).fetchone()
        try:
            known = _object_hashes_for_manifest(h) if existing is not None else None
        except ManifestUnreadable as e:
            logging.warning("%s; storing it again", e)
            known = None
        if known is not None:
            _abort_if_objects_missing(db, known)
            # Restart the GC safety window: the client is about to commit this.
            db.execute("UPDATE manifests SET created_at = ? WHERE hash = ?",
                       (now_seconds(), h))
            return jsonify({"hash": h, "total_size_bytes": existing["size_bytes"],
                            "entry_count": existing["entry_count"]})
    # Parse the (potentially multi-MB) manifest body with orjson when
    # available. orjson reads bytes directly (no .decode() copy) and is
    # ~3-4x faster on big bodies than stdlib json. Falls back cleanly
    # if orjson isn't installed (dev environments).
    try:
        if _orjson is not None:
            doc = _orjson.loads(raw)
        else:
            doc = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError, ValueError) as e:
        abort(400, f"manifest not valid JSON: {e}")
    if not isinstance(doc, dict) or doc.get("format") != 1:
        abort(400, "manifest format must be 1")
    entries = doc.get("entries")
    if not isinstance(entries, list):
        abort(400, "entries must be an array")

    total_size = 0
    referenced_hashes: list[str] = []
    seen_paths: set[str] = set()
    last_path = ""
    _t_validate = time.perf_counter()
    for e in entries:
        if not isinstance(e, dict):
            abort(400, "entry must be an object")
        path = e.get("path")
        if not isinstance(path, str) or not _valid_manifest_path(path):
            abort(400, f"invalid manifest path: {path!r}")
        if path in seen_paths:
            abort(400, f"duplicate path: {path}")
        if path <= last_path and seen_paths:
            abort(400, f"entries not in canonical sort order at {path}")
        seen_paths.add(path); last_path = path

        kind = e.get("kind")
        if kind is None:
            # File entry: {path, hash, size}
            ehash = e.get("hash"); size = e.get("size")
            if not _valid_hash(ehash):
                abort(400, f"invalid entry hash for {path}")
            if not isinstance(size, int) or size < 0:
                abort(400, f"invalid entry size for {path}")
            total_size += size
            referenced_hashes.append(ehash)
        elif kind == "region":
            # Region entry: {path, kind:"region", size, chunks:[…]}
            size = e.get("size")
            if not isinstance(size, int) or size < 0:
                abort(400, f"invalid entry size for {path}")
            chunks = e.get("chunks")
            if not isinstance(chunks, list):
                abort(400, f"chunks must be an array for {path}")
            total_size += size
            seen_slot_idx: set[int] = set()
            last_slot_idx = -1
            for c in chunks:
                if not isinstance(c, dict):
                    abort(400, f"chunk must be an object in {path}")
                cx = c.get("x"); cz = c.get("z")
                chash = c.get("h"); csize = c.get("s"); cts = c.get("t")
                if not isinstance(cx, int) or not 0 <= cx < 32:
                    abort(400, f"invalid chunk x={cx!r} in {path}")
                if not isinstance(cz, int) or not 0 <= cz < 32:
                    abort(400, f"invalid chunk z={cz!r} in {path}")
                idx = cz * 32 + cx
                if idx in seen_slot_idx:
                    abort(400, f"duplicate chunk slot ({cx},{cz}) in {path}")
                if idx <= last_slot_idx:
                    abort(400, f"chunks not sorted by (z,x) at ({cx},{cz}) in {path}")
                seen_slot_idx.add(idx); last_slot_idx = idx
                if not _valid_hash(chash):
                    abort(400, f"invalid chunk hash in {path}")
                if not isinstance(csize, int) or csize < 0:
                    abort(400, f"invalid chunk size in {path}")
                if not isinstance(cts, int):
                    abort(400, f"invalid chunk timestamp in {path}")
                referenced_hashes.append(chash)
        else:
            abort(400, f"unknown entry kind {kind!r} for {path}")

    profiler.note("manifest.validate", (time.perf_counter() - _t_validate) * 1000.0)
    distinct = list(set(referenced_hashes))
    # Fail before writing anything if an object was never uploaded.
    _abort_if_objects_missing(db, distinct)

    # Write JSON to disk (atomic), then upsert index row. Write it even if the
    # file exists: a power cut during an earlier attempt can leave it empty.
    path = _manifest_path(h)
    with profiler.span("manifest.write_file"):
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_name(f"{h}.tmp.{secrets.token_hex(6)}")
        try:
            tmp.write_bytes(raw)
            _publish_object(tmp, path)
        except Exception:
            tmp.unlink(missing_ok=True)
            raise
    if TUNING.safe_writes and hasattr(os, "sync"):
        # One flush covers this manifest and every object uploaded for it, so
        # a power cut can't leave a confirmed save pointing at empty files.
        with profiler.span("manifest.disk_sync"):
            os.sync()
    with profiler.span("manifest.db_insert"), _STORE_LOCK:
        # Check again now that GC can't run in between.
        _abort_if_objects_missing(db, distinct)
        if not path.exists():
            # GC swept an old copy of this same manifest. The client sends it again.
            abort(409, "manifest was cleaned up while it was being stored")
        db.execute(
            "INSERT INTO manifests (hash, size_bytes, entry_count, created_at) "
            "VALUES (?, ?, ?, ?) ON CONFLICT(hash) DO UPDATE SET created_at = excluded.created_at",
            (h, total_size, len(entries), now_seconds()),
        )
    # Eager-populate the per-manifest cache so the next GC / storage-
    # stats / world-detail call doesn't have to re-parse the JSON we
    # already have in memory.
    _cache_manifest_hashes(h, distinct)
    return jsonify({"hash": h, "total_size_bytes": total_size, "entry_count": len(entries)})


@app.get("/api/manifests/<hash_hex>")
def get_manifest(hash_hex: str):
    """Return the canonical JSON for a stored manifest."""
    if not _valid_hash(hash_hex):
        abort(400, "invalid hash")
    path = _manifest_path(hash_hex)
    if not path.exists():
        abort(404)
    return send_file(path, mimetype="application/json",
                     as_attachment=False, download_name=f"{hash_hex}.json")


@app.post("/api/worlds/<world_id>/commit")
def commit_world(world_id: str):  # spans: commit.tx / commit.prune / commit.gc
    """Finalise a new version. Invariants:
      - lease token re-checked at commit time (not just at acquire)
      - base_version re-checked at commit time (optimistic concurrency)
      - lease cleared in the SAME transaction that bumps current_version
      - the manifest must already be stored (POST /api/manifests first),
        which means every referenced object is already stored too —
        partial commits are impossible.
    """
    body = request.get_json(force=True) or {}
    token = body.get("lease_token") or request.headers.get("X-Lease-Token")
    base_version = body.get("base_version")
    manifest_hash = body.get("manifest_hash")
    if not token or base_version is None or not manifest_hash:
        abort(400, "lease_token, base_version, manifest_hash required")
    if not _valid_hash(manifest_hash):
        abort(400, "invalid manifest_hash")
    mod_set_json, mod_set_hash = _normalise_mod_set(body.get("mod_set"))

    db = get_db()
    _t_commit_tx = time.perf_counter()
    db.execute("BEGIN IMMEDIATE")
    try:
        world = db.execute("SELECT * FROM worlds WHERE world_id = ?", (world_id,)).fetchone()
        if world is None:
            abort(404)
        if world["lease_token_hash"] != hash_token(token):
            abort(409, "lease token does not match")
        if (world["lease_expires_at"] or 0) <= now_seconds():
            abort(409, "lease expired")
        if base_version != world["current_version"]:
            abort(409, f"base_version {base_version} != current {world['current_version']}")

        manifest_row = db.execute(
            "SELECT size_bytes, entry_count FROM manifests WHERE hash = ?",
            (manifest_hash,),
        ).fetchone()
        if manifest_row is None:
            abort(409, "manifest_hash not stored; POST /api/manifests first")

        # Preserve the previously-known mod set when the client didn't send one
        # (e.g. an older mod version pre-dating drift detection).
        effective_mod_set_hash = mod_set_hash if mod_set_hash is not None else world["mod_set_hash"]
        effective_mod_set_json = mod_set_json if mod_set_json is not None else world["mod_set_json"]

        new_version = world["current_version"] + 1
        now = now_seconds()
        db.execute(
            "INSERT INTO world_versions (world_id, version, manifest_hash, "
            "                            created_by, created_at, total_size_bytes, parent_version, "
            "                            needs_json) "
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            (world_id, new_version, manifest_hash,
             world["lease_owner_account"] or "?", now,
             manifest_row["size_bytes"], world["current_version"],
             world["lease_needs_json"] or _world_needs_json(db, world_id)),
        )
        # Invariant: clear lease in the same tx as the version bump.
        # Also clear the checkpoint pointer — the commit incorporates it
        # (the manifest_hash being committed is either the same as the
        # checkpoint hash, or a superset uploaded by the player after it).
        db.execute(
            "UPDATE worlds "
            "   SET current_version = ?, current_manifest_hash = ?, "
            "       state = 'AVAILABLE', lease_owner_account = NULL, "
            "       lease_owner_display_name = NULL, lease_token_hash = NULL, "
            "       lease_expires_at = NULL, "
            "       agreed_heartbeat_seconds = NULL, agreed_lease_seconds = NULL, "
            "       checkpoint_manifest_hash = NULL, "
            "       checkpoint_at = NULL, "
            "       checkpoint_by = NULL, "
            "       mod_set_hash = ?, "
            "       mod_set_json = ?, "
            "       updated_at = ? "
            " WHERE world_id = ?",
            (new_version, manifest_hash,
             effective_mod_set_hash, effective_mod_set_json,
             now, world_id),
        )
        write_audit(db, world_id, world["lease_owner_account"], "commit",
                    {"version": new_version,
                     "manifest_hash": manifest_hash,
                     "size": manifest_row["size_bytes"],
                     "entries": manifest_row["entry_count"]})
        db.execute("COMMIT")
    except Exception:
        db.execute("ROLLBACK")
        raise
    profiler.note("commit.tx", (time.perf_counter() - _t_commit_tx) * 1000.0)
    _invalidate_storage_stats_cache()

    _t_prune = time.perf_counter()
    try:
        _prune_old_versions(world_id, RETAIN_VERSIONS)
    except Exception as e:
        logging.warning("retention pruning failed for %s: %s", world_id, e)
    profiler.note("commit.prune", (time.perf_counter() - _t_prune) * 1000.0)

    if AUTO_GC_AFTER_COMMIT:
        # Run GC on a daemon thread so the client doesn't wait for it. It is
        # safe alongside other requests: see _gc_objects_and_manifests.
        threading.Thread(
            target=_gc_in_background,
            args=(world_id, new_version),
            name="auto-gc",
            daemon=True,
        ).start()

    return jsonify({"new_version": new_version, "manifest_hash": manifest_hash})


def _gc_in_background(world_id: str, new_version: int) -> None:
    """Run after-commit GC off the request thread. Opens its own DB
    connection — the request thread's g._db is not safe to share."""
    t0 = time.perf_counter()
    try:
        gc_conn = sqlite3.connect(DB_PATH, isolation_level=None, timeout=DB_BUSY_SECONDS)
        gc_conn.row_factory = sqlite3.Row
        try:
            _delete_abandoned_shares(gc_conn)
            result = _gc_objects_and_manifests(gc_conn)
            if result["removed_objects"] or result["removed_manifests"]:
                logging.info(
                    "auto-gc after commit %s v%d (bg): -%d objects (%.2f MiB) -%d manifests in %.0fms",
                    world_id, new_version,
                    result["removed_objects"], result["freed_object_bytes"] / 1024 / 1024,
                    result["removed_manifests"],
                    (time.perf_counter() - t0) * 1000.0)
                _invalidate_storage_stats_cache()
        finally:
            gc_conn.close()
    except Exception as e:
        logging.warning("auto-gc after commit failed for %s: %s", world_id, e)


@app.post("/api/worlds/<world_id>/checkpoint")
def checkpoint_world(world_id: str):
    """Mid-play checkpoint. Stores a pointer on the world row to the most
    recent manifest the playing client uploaded, and extends the lease
    window. Does NOT bump current_version — checkpoints are scaffolding,
    not published versions.

    The pointer survives LEASED → DIRTY so an admin (or the same account
    on a recovery reconnect) can fall back to this snapshot if the
    playing client never lands a clean /commit. /commit clears the
    pointer (commit incorporates it).
    """
    body = request.get_json(force=True) or {}
    token = body.get("lease_token") or request.headers.get("X-Lease-Token")
    base_version = body.get("base_version")
    manifest_hash = body.get("manifest_hash")
    if not token or base_version is None or not manifest_hash:
        abort(400, "lease_token, base_version, manifest_hash required")
    if not _valid_hash(manifest_hash):
        abort(400, "invalid manifest_hash")
    mod_set_json, mod_set_hash = _normalise_mod_set(body.get("mod_set"))

    db = get_db()
    db.execute("BEGIN IMMEDIATE")
    try:
        world = db.execute("SELECT * FROM worlds WHERE world_id = ?", (world_id,)).fetchone()
        if world is None:
            abort(404)
        if world["lease_token_hash"] != hash_token(token):
            abort(409, "lease token does not match")
        if (world["lease_expires_at"] or 0) <= now_seconds():
            abort(409, "lease expired")
        if base_version != world["current_version"]:
            abort(409, f"base_version {base_version} != current {world['current_version']}")
        if world["state"] != "LEASED":
            abort(409, f"checkpoint requires LEASED state, world is {world['state']}")
        if db.execute("SELECT 1 FROM manifests WHERE hash = ?",
                      (manifest_hash,)).fetchone() is None:
            abort(409, "manifest_hash not stored; POST /api/manifests first")

        effective_mod_set_hash = mod_set_hash if mod_set_hash is not None else world["mod_set_hash"]
        effective_mod_set_json = mod_set_json if mod_set_json is not None else world["mod_set_json"]

        now = now_seconds()
        # Extend the lease by the agreed window — a successful checkpoint
        # is a strong heartbeat. Without this the player could checkpoint
        # right before their lease expired and still get DIRTY'd seconds
        # later because the lease clock ran independently.
        new_expires = now + (world["agreed_lease_seconds"] or 180)
        db.execute(
            "UPDATE worlds "
            "   SET checkpoint_manifest_hash = ?, "
            "       checkpoint_at = ?, "
            "       checkpoint_by = ?, "
            "       lease_expires_at = ?, "
            "       lease_unconfirmed = 0, "
            "       mod_set_hash = ?, "
            "       mod_set_json = ?, "
            "       updated_at = ? "
            " WHERE world_id = ?",
            (manifest_hash, now, world["lease_owner_account"], new_expires,
             effective_mod_set_hash, effective_mod_set_json, now, world_id),
        )
        write_audit(db, world_id, world["lease_owner_account"], "checkpoint",
                    {"manifest_hash": manifest_hash})
        db.execute("COMMIT")
    except Exception:
        db.execute("ROLLBACK")
        raise

    return jsonify({
        "manifest_hash": manifest_hash,
        "lease_expires_at": new_expires,
    })


def _prune_old_versions(world_id: str, keep: int) -> None:
    """Delete all but the latest {@code keep} versions for a world.

    Deletes both the on-disk zip and the world_versions row. Never touches
    the world's current_version pointer — it always references the latest
    version, which is by definition retained. Setting keep=0 disables.
    """
    if keep <= 0:
        return
    db = get_db()
    # Pinned versions are excluded from the retention window entirely:
    # they don't count against `keep`, and they're never deleted. Drop
    # them out of the candidate set up front so the "keep latest N
    # unpinned" semantics are obvious.
    rows = db.execute(
        "SELECT version FROM world_versions "
        " WHERE world_id = ? AND pinned = 0 "
        " ORDER BY version DESC",
        (world_id,),
    ).fetchall()
    if len(rows) <= keep:
        return
    pruned = 0
    for r in rows[keep:]:
        db.execute(
            "DELETE FROM world_versions WHERE world_id = ? AND version = ? AND pinned = 0",
            (world_id, r["version"]),
        )
        pruned += 1
    if pruned:
        write_audit(db, world_id, None, "versions_pruned",
                    {"pruned": pruned, "kept": keep})
        logging.info("retention: pruned %d old versions for %s (kept latest %d)",
                     pruned, world_id, keep)
    # Objects orphaned by the pruned rows stay on disk until the object
    # GC sweep reclaims them.


@app.get("/api/worlds/<world_id>/manifest")
def world_manifest(world_id: str):
    """Return the manifest hash of the world's current version."""
    _require_world_access(world_id)
    row = get_db().execute(
        "SELECT manifest_hash FROM world_versions WHERE world_id = ? "
        " ORDER BY version DESC LIMIT 1", (world_id,)
    ).fetchone()
    if row is None:
        abort(404, "no versions yet")
    return jsonify({"manifest_hash": row["manifest_hash"]})


@app.get("/api/worlds/<world_id>/versions")
def world_versions(world_id: str):
    _require_world_access(world_id)
    rows = get_db().execute(
        "SELECT version, manifest_hash, created_by, created_at, total_size_bytes "
        "  FROM world_versions WHERE world_id = ? ORDER BY version DESC",
        (world_id,),
    ).fetchall()
    return jsonify({"versions": [dict(r) for r in rows]})


# ----- Admin -----


_STORAGE_STATS_CACHE: tuple[float, dict] | None = None
_STORAGE_STATS_TTL = 15.0


def _invalidate_storage_stats_cache() -> None:
    """Called from write paths that grow/shrink storage so the dashboard
    doesn't show stale numbers immediately after a user action."""
    global _STORAGE_STATS_CACHE
    _STORAGE_STATS_CACHE = None


# ---------------------------------------------------------------------------
# Process-wide cache of every sha256 currently in storage_objects.
#
# Used by /api/objects/missing and the object-existence check inside
# POST /api/manifests. Each request previously paid ~600-700 ms on the
# Pi re-faulting the storage_objects table off SD: PRAGMA cache_size is
# per-connection and every Flask request gets a fresh connection, so
# the SQLite page cache was cold every time. Keeping the set hot in
# Python skips that entirely after the first warm-up.
#
# Invariants:
#   - On insert into storage_objects, call _object_hashes_add(h).
#   - On delete from storage_objects, call _object_hashes_remove(h)
#     OR _invalidate_object_hashes_cache() if bulk.
#   - The cache is None until first read, then lazily filled by the
#     reader from the current DB snapshot.
#   - Every access goes through the lock below, so request threads and
#     the background GC thread can share it.
# ---------------------------------------------------------------------------

_OBJECT_HASHES_CACHE: set[str] | None = None
_OBJECT_HASHES_LOCK = threading.Lock()


def _all_object_hashes(db: sqlite3.Connection) -> set[str]:
    """Return the set of every stored object's sha256, building/holding
    a process-wide cache on first access."""
    global _OBJECT_HASHES_CACHE
    with _OBJECT_HASHES_LOCK:
        if _OBJECT_HASHES_CACHE is None:
            _OBJECT_HASHES_CACHE = {
                r[0] for r in db.execute("SELECT sha256 FROM storage_objects").fetchall()
            }
        # Return a snapshot copy so callers can iterate without holding
        # the lock. Cheap (~10ms for 20k entries on the Pi) compared to
        # the SD-card cold-page read we just avoided.
        return _OBJECT_HASHES_CACHE.copy()


def _object_hashes_add(hash_hex: str) -> None:
    """Record a newly-stored object in the cache. Cheap no-op if the
    cache hasn't been built yet — it'll pick the hash up on first
    rebuild."""
    global _OBJECT_HASHES_CACHE
    with _OBJECT_HASHES_LOCK:
        if _OBJECT_HASHES_CACHE is not None:
            _OBJECT_HASHES_CACHE.add(hash_hex)


def _object_hashes_remove(hash_hex: str) -> None:
    """Drop a deleted object from the cache."""
    global _OBJECT_HASHES_CACHE
    with _OBJECT_HASHES_LOCK:
        if _OBJECT_HASHES_CACHE is not None:
            _OBJECT_HASHES_CACHE.discard(hash_hex)


def _invalidate_object_hashes_cache() -> None:
    """Throw the cache away. Use after bulk operations (GC, restore)
    where targeted add/remove would be tedious."""
    global _OBJECT_HASHES_CACHE
    with _OBJECT_HASHES_LOCK:
        _OBJECT_HASHES_CACHE = None


# ---------------------------------------------------------------------------
# Per-manifest object-hash set cache (v1.1.2).
#
# Replaces the `manifest_objects` table denormalisation. The old design
# wrote ~25k rows into manifest_objects on every commit so the GC could
# JOIN to find live objects. That cost ~2.4 s per commit on a chunk-
# aware manifest. Instead we parse the manifest JSON files from disk on
# demand and cache the resulting hash set in memory.
#
# Live-manifest count per world is small (current_version + recent
# checkpoints), typically <20 total. Each set holds ~11k 64-char hashes
# = ~700 KB; 20 sets = ~15 MiB worst case. Comfortably under the Pi's
# RAM budget.
#
# Population:
#   - post_manifest: caches immediately on first store, no later parse
#     needed.
#   - GC, storage_stats, admin_world_detail: lazy-load on miss.
#   - GC: invalidates when it unlinks a manifest's JSON file.
# ---------------------------------------------------------------------------

_MANIFEST_HASHES_CACHE: dict[str, frozenset[str]] = {}
_MANIFEST_HASHES_LOCK = threading.Lock()


def _extract_object_hashes_from_manifest_doc(doc) -> set[str]:
    """Return every object hash referenced by a parsed manifest JSON.
    Handles both the v1.0 flat shape ({path, hash, size}) and the
    chunk-aware shape (kind:'region' with nested chunks)."""
    out: set[str] = set()
    if not isinstance(doc, dict):
        return out
    for e in doc.get("entries", []):
        if not isinstance(e, dict):
            continue
        if e.get("kind") == "region":
            for c in e.get("chunks", []):
                if isinstance(c, dict):
                    h = c.get("h")
                    if isinstance(h, str):
                        out.add(h)
        else:
            h = e.get("hash")
            if isinstance(h, str):
                out.add(h)
    return out


class ManifestUnreadable(Exception):
    """A stored manifest's file is missing, damaged, or could not be read."""


def _object_hashes_for_manifest(manifest_hash: str) -> frozenset[str]:
    """The objects a stored manifest refers to. Cached.

    Raises ManifestUnreadable rather than returning an empty set: GC deletes
    whatever no manifest refers to, so "could not read it" must never look
    like "it needs nothing". Failures aren't cached, because the next read may
    work.
    """
    cached = _MANIFEST_HASHES_CACHE.get(manifest_hash)
    if cached is not None:
        return cached
    try:
        raw = _manifest_path(manifest_hash).read_bytes()
    except OSError as e:
        raise ManifestUnreadable(f"could not read manifest {manifest_hash}: {e}") from e
    if hashlib.sha256(raw).hexdigest() != manifest_hash:
        raise ManifestUnreadable(f"manifest {manifest_hash} is damaged on disk")
    doc = _orjson.loads(raw) if _orjson is not None else json.loads(raw)
    result = frozenset(_extract_object_hashes_from_manifest_doc(doc))
    _cache_manifest_hashes(manifest_hash, result)
    return result


def _object_hashes_for_display(manifest_hash: str) -> frozenset[str]:
    """Like _object_hashes_for_manifest, for pages that only show totals: an
    unreadable manifest counts as empty."""
    try:
        return _object_hashes_for_manifest(manifest_hash)
    except ManifestUnreadable as e:
        logging.warning("%s", e)
        return frozenset()


def _cache_manifest_hashes(manifest_hash: str, hashes) -> None:
    """Eager-populate the per-manifest cache. Called from post_manifest
    so the freshly-written manifest doesn't need re-parsing from disk."""
    with _MANIFEST_HASHES_LOCK:
        _MANIFEST_HASHES_CACHE[manifest_hash] = frozenset(hashes)


def _drop_manifest_hashes(manifest_hash: str) -> None:
    """Forget a manifest — called from GC after the file is unlinked."""
    with _MANIFEST_HASHES_LOCK:
        _MANIFEST_HASHES_CACHE.pop(manifest_hash, None)


def _storage_stats(db: sqlite3.Connection) -> dict:
    """Snapshot of the object store: how much is on disk, how much of it
    is reachable from a current version, and what the implied dedup looks
    like. Cheap in absolute terms but adds up on a Pi when 1000 rows have
    to be scanned for the live-set join, so we cache for a few seconds
    (the dashboard auto-refreshes every 15s anyway)."""
    global _STORAGE_STATS_CACHE
    now = time.time()
    cached = _STORAGE_STATS_CACHE
    if cached is not None and (now - cached[0]) < _STORAGE_STATS_TTL:
        return cached[1]
    stats = _compute_storage_stats(db)
    _STORAGE_STATS_CACHE = (now, stats)
    return stats


def _compute_storage_stats(db: sqlite3.Connection) -> dict:
    n_obj, on_disk = db.execute(
        "SELECT COUNT(*), COALESCE(SUM(size_bytes), 0) FROM storage_objects"
    ).fetchone()
    n_man = db.execute("SELECT COUNT(*) FROM manifests").fetchone()[0]
    logical_sum = db.execute(
        "SELECT COALESCE(SUM(total_size_bytes), 0) FROM world_versions"
    ).fetchone()[0]
    # Live: objects reachable from any current world_versions row. v1.1.2
    # reads this via the per-manifest cache (parsing JSON files on miss)
    # instead of joining the manifest_objects table — saves keeping that
    # denormalised table in sync on the commit path.
    live_manifest_hashes = {
        h for (h,) in db.execute("SELECT DISTINCT manifest_hash FROM world_versions").fetchall()
    }
    live_hashes: set[str] = set()
    for mh in live_manifest_hashes:
        live_hashes.update(_object_hashes_for_display(mh))
    if live_hashes:
        # Chunked IN is fine here — live_hashes is bounded by world size,
        # and storage_stats is cached for 15s so we eat this cost rarely.
        live_n = 0
        live_bytes = 0
        hashes_list = list(live_hashes)
        for i in range(0, len(hashes_list), 500):
            chunk = hashes_list[i:i+500]
            row = db.execute(
                f"SELECT COUNT(*), COALESCE(SUM(size_bytes), 0) FROM storage_objects "
                f"WHERE sha256 IN ({','.join('?' * len(chunk))})",
                chunk,
            ).fetchone()
            live_n += row[0]
            live_bytes += row[1]
    else:
        live_n, live_bytes = 0, 0
    # NB: live_bytes counts each present hash exactly once (the IN-list
    # is built from a Python set), so it's genuine disk-bytes-still-
    # needed, not the over-counted logical sum.
    return {
        "objects_count":     n_obj,
        "objects_on_disk":   on_disk,
        "manifests_count":   n_man,
        "live_objects":      live_n,
        "live_bytes":        live_bytes,
        "orphan_objects":    n_obj - live_n,
        "orphan_bytes":      on_disk - live_bytes,
        "logical_bytes":     logical_sum,
        # Dedup ratio = logical / live. >1 means versions share content.
        # 1.0 means every commit changed every file (worst case).
        "dedup_ratio":       (logical_sum / live_bytes) if live_bytes else 0.0,
    }


@app.get("/api/admin/storage")
def admin_storage():
    _require_api_admin()
    return jsonify(_storage_stats(get_db()))


# How long GC leaves unreferenced objects alone, so it can't delete a
# concurrent upload that hasn't been committed yet. It has to outlast the
# slowest upload: 1 GB at 1 Mbit/s takes over two hours.
_GC_SAFETY_WINDOW_SECONDS = max(0, int(os.environ.get("SHARED_WORLD_GC_SAFETY_SECONDS", 6 * 3600)))

# Held while GC deletes a batch, and while a manifest is checked and recorded,
# so GC can't remove an object between those two steps.
_STORE_LOCK = threading.Lock()

# Sweep batch size: how many orphans we delete per BEGIN/COMMIT. Each batch
# = one fsync on the SD card, so larger batches amortise commit cost but
# extend the write-lock window. 1000 ≈ 1-2 s of SD I/O on a Pi, short
# enough that a player's commit waiting behind GC sees acceptable latency.
_GC_SWEEP_BATCH = 1000
# Cooperative yield between batches: lets the request-thread (or another
# writer) grab the write lock before we begin the next batch. Without
# this, two batched txs back-to-back can starve a contending writer for
# the full duration of the sweep.
_GC_YIELD_MS = 25

# Process-wide GC status. Read by the dashboard via /admin/api/gc/status.
# The single status slot is fine because we hold _GC_RUNNING_LOCK in
# _gc_objects_and_manifests — only one sweep is in flight at a time;
# concurrent attempts skip.
_GC_RUNNING_LOCK = threading.Lock()
_GC_STATUS_LOCK = threading.Lock()
_GC_STATUS: dict = {
    "state": "idle",     # idle | running | done | error | skipped
    "phase": None,       # mark | sweep_manifests | sweep_objects
    "total": 0,
    "done": 0,
    "removed_manifests": 0,
    "removed_objects": 0,
    "freed_bytes": 0,
    "started_at": None,
    "finished_at": None,
    "error": None,
}


def _gc_status_set(**fields) -> None:
    with _GC_STATUS_LOCK:
        _GC_STATUS.update(fields)


def _gc_status_incr(**fields) -> None:
    with _GC_STATUS_LOCK:
        for k, v in fields.items():
            _GC_STATUS[k] = _GC_STATUS.get(k, 0) + v


def _gc_status_snapshot() -> dict:
    with _GC_STATUS_LOCK:
        return dict(_GC_STATUS)


def _gc_objects_and_manifests(db: sqlite3.Connection,
                              safety_window_seconds: int = _GC_SAFETY_WINDOW_SECONDS) -> dict:
    """Mark-and-sweep across objects and manifests.

    Live set:
      - Manifests reachable from any world_versions row.
      - Manifests a world's mid-play checkpoint points at.
      - Objects referenced by any live manifest.
      - Anything created within the last
        ``_GC_SAFETY_WINDOW_SECONDS`` seconds, regardless of whether
        it's currently referenced (it may be an in-flight upload that
        hasn't yet been committed to a manifest / world_versions row).

    Everything else in storage_objects / manifests / on-disk gets unlinked.
    Idempotent. Safe to run repeatedly.

    Raises ManifestUnreadable, before deleting anything that could be in use,
    if a manifest in the live set can't be read: there is no telling which
    objects it needs.

    The sweep walks orphans in ``_GC_SWEEP_BATCH``-sized chunks, each
    inside its own BEGIN IMMEDIATE / COMMIT — collapsing what was
    previously one fsync-per-row into one fsync-per-batch (~8× faster
    on a Pi SD card). Between batches we sleep ``_GC_YIELD_MS`` so a
    contending writer (player commit) can grab the write lock without
    waiting for the whole sweep.

    Concurrent calls (commit-GC + delete-GC overlap) skip the second
    attempt — the sweep is idempotent, doubling it is just wasted work.

    The safety window matters because GC after a commit may run on a
    background thread while another client is mid-upload of the *next*
    manifest. Without it, the in-flight manifest would look orphaned
    (no world_versions row references it yet) and get deleted from
    under the uploader.
    """
    if not _GC_RUNNING_LOCK.acquire(blocking=False):
        _gc_status_set(state="skipped")
        return {
            "removed_manifests": 0, "removed_objects": 0,
            "freed_manifest_bytes": 0, "freed_object_bytes": 0,
            "skipped": True,
        }
    try:
        _gc_status_set(state="running", phase="mark",
                       total=0, done=0,
                       removed_manifests=0, removed_objects=0, freed_bytes=0,
                       started_at=now_seconds(), finished_at=None, error=None)
        cutoff = now_seconds() - safety_window_seconds
        # Mark phase — read-only. WAL keeps this off the request thread's path.
        live_man = _gc_live_manifests(db, cutoff)
        all_man = {h for (h,) in db.execute("SELECT hash FROM manifests").fetchall()}
        dead_man = list(all_man - live_man)

        live_obj: set[str] = set()
        for mh in live_man:
            live_obj.update(_object_hashes_for_manifest(mh))
        live_obj.update(h for (h,) in db.execute(
            "SELECT sha256 FROM storage_objects WHERE created_at >= ?", (cutoff,)).fetchall())
        all_obj = {h for (h,) in db.execute("SELECT sha256 FROM storage_objects").fetchall()}
        dead_obj = list(all_obj - live_obj)

        _gc_status_set(total=len(dead_man) + len(dead_obj),
                       phase="sweep_manifests")

        def newly_live_manifests() -> set[str]:
            return _gc_live_manifests(db, cutoff) - live_man

        def newly_live_objects() -> set[str]:
            return {h for mh in newly_live_manifests()
                    for h in _object_hashes_for_manifest(mh)}

        removed_manifests, freed_manifest_bytes = _gc_sweep_batched(
            db, dead_man, _manifest_path,
            "DELETE FROM manifests WHERE hash = ? AND created_at < ?", cutoff,
            newly_live_manifests,
            _drop_manifest_hashes,
            phase="sweep_manifests",
            counter_key="removed_manifests",
        )
        _gc_status_set(phase="sweep_objects")
        removed_objects, freed_object_bytes = _gc_sweep_batched(
            db, dead_obj, _object_path,
            "DELETE FROM storage_objects WHERE sha256 = ? AND created_at < ?", cutoff,
            newly_live_objects,
            _object_hashes_remove,
            phase="sweep_objects",
            counter_key="removed_objects",
        )

        if dead_man or dead_obj:
            _invalidate_storage_stats_cache()
        _gc_status_set(state="done", phase=None,
                       finished_at=now_seconds())
        return {
            "removed_manifests": removed_manifests,
            "removed_objects":   removed_objects,
            "freed_manifest_bytes": freed_manifest_bytes,
            "freed_object_bytes":   freed_object_bytes,
        }
    except Exception as e:
        _gc_status_set(state="error", phase=None,
                       finished_at=now_seconds(), error=str(e))
        raise
    finally:
        _GC_RUNNING_LOCK.release()


def _gc_live_manifests(db: sqlite3.Connection, cutoff: int) -> set[str]:
    """Manifests GC must keep: published versions, checkpoints, and anything
    recent enough to belong to an upload that is still going."""
    return {h for (h,) in db.execute(
        "SELECT manifest_hash FROM world_versions "
        "UNION SELECT checkpoint_manifest_hash FROM worlds "
        "       WHERE checkpoint_manifest_hash IS NOT NULL "
        "UNION SELECT hash FROM manifests WHERE created_at >= ?", (cutoff,)).fetchall()}


def _gc_sweep_batched(db: sqlite3.Connection,
                      dead: list[str],
                      path_for,
                      delete_sql: str,
                      cutoff: int,
                      newly_live,
                      cache_drop,
                      phase: str,
                      counter_key: str) -> tuple[int, int]:
    """Unlink + delete the given dead set in BEGIN/COMMIT chunks of
    ``_GC_SWEEP_BATCH`` rows, yielding ``_GC_YIELD_MS`` between batches.
    Skips anything that came back into use since the mark phase.
    Returns (rows removed, bytes freed on disk)."""
    removed_total = 0
    freed_total = 0
    for i in range(0, len(dead), _GC_SWEEP_BATCH):
        batch = dead[i:i + _GC_SWEEP_BATCH]
        batch_freed = 0
        removed = []
        with _STORE_LOCK:
            db.execute("BEGIN IMMEDIATE")
            try:
                spared = newly_live()
                for h in batch:
                    if h in spared or db.execute(delete_sql, (h, cutoff)).rowcount != 1:
                        continue
                    p = path_for(h)
                    try:
                        size = p.stat().st_size
                        p.unlink()
                        batch_freed += size
                    except FileNotFoundError:
                        pass
                    except OSError as e:
                        logging.warning("gc: could not remove %s: %s", p, e)
                    removed.append(h)
                db.execute("COMMIT")
            except Exception:
                db.execute("ROLLBACK")
                raise
            finally:
                # Also after a rollback: files may already be gone, and a
                # hash missing from the cache only costs a repeat upload.
                for h in removed:
                    cache_drop(h)
        removed_total += len(removed)
        freed_total += batch_freed
        _gc_status_incr(done=len(batch), freed_bytes=batch_freed,
                        **{counter_key: len(removed)})
        # Cooperative yield: let a contending writer grab the lock.
        time.sleep(_GC_YIELD_MS / 1000.0)
    return removed_total, freed_total


@app.post("/admin/gc")
@admin_required
def admin_gc():
    """Kick off GC on a daemon thread and return immediately. The
    dashboard's GC progress widget reports the running sweep.

    htmx caller (the dashboard's Run-GC button after v1.1.8): returns
    204 + HX-Trigger toast. No body swap — the progress bar partial
    is already polling and will pick up the running sweep within ~2s.

    Legacy caller (curl / non-htmx form post): 302 + Flask flash, for
    back-compat with any external scripts."""
    actor = g.admin_user["user_id"]

    def _bg():
        try:
            conn = sqlite3.connect(DB_PATH, isolation_level=None, timeout=DB_BUSY_SECONDS)
            conn.row_factory = sqlite3.Row
            try:
                result = _gc_objects_and_manifests(conn)
                if not result.get("skipped"):
                    write_audit(conn, None, actor, "object_gc", result)
            finally:
                conn.close()
        except Exception as e:
            logging.warning("admin gc failed: %s", e)

    threading.Thread(target=_bg, name="admin-gc", daemon=True).start()
    if _is_htmx():
        resp = make_response("", 204)
        return trigger_toast(resp, "ok",
                             "GC started — progress shown on the dashboard.")
    flash("GC started — progress shown on the dashboard.", "ok")
    return redirect(url_for("admin_dashboard"))


@app.get("/admin/api/gc/status")
@admin_required
def admin_gc_status():
    """Live snapshot of the current/last GC sweep. Dashboard polls this
    while ``state == 'running'``."""
    return jsonify(_gc_status_snapshot())


@app.get("/api/admin/audit-events")
def admin_audit():
    _require_api_admin()
    rows = get_db().execute(
        "SELECT event_id, world_id, actor_user_id, event_type, detail_json, created_at "
        "  FROM audit_events ORDER BY event_id DESC LIMIT 200"
    ).fetchall()
    return jsonify({"events": [dict(r) for r in rows]})


# ---------------------------------------------------------------------------
# Admin dashboard (server-rendered HTML)
# ---------------------------------------------------------------------------

# Event types that are pure system bookkeeping. Hidden by default in the
# admin events page to keep "what did humans do" visible without scrolling.
_SYSTEM_EVENT_TYPES = {
    "lease_expired_to_dirty",
    "dirty_expired_to_available",
    "versions_pruned",
}


@app.template_filter("relative_time")
def _relative_time(value):
    """Jinja filter: epoch seconds → '5 minutes ago' style."""
    if not value:
        return "never"
    delta = now_seconds() - int(value)
    if delta < 0:
        return "in the future"
    if delta < 60:
        return f"{delta}s ago"
    if delta < 3600:
        return f"{delta // 60}m ago"
    if delta < 86400:
        return f"{delta // 3600}h ago"
    return f"{delta // 86400}d ago"


@app.template_filter("absolute_time")
def _absolute_time(value):
    if not value:
        return "—"
    return time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(int(value)))


@app.get("/admin/login")
def admin_login():
    # Already signed in? Bounce to the dashboard. Check both the new
    # stateless cookie and the legacy Flask session.
    if (_verify_admin_auth(request.cookies.get(ADMIN_AUTH_COOKIE))
            or session.get("admin_user")):
        return redirect(url_for("admin_dashboard"))
    return render_template("login.html",
                           next_url=request.args.get("next", ""))


@app.post("/admin/login")
def admin_login_submit():
    user_id = (request.form.get("user_id") or "").strip()
    token = (request.form.get("token") or "").strip()
    next_url = (request.form.get("next") or "").strip()
    if not user_id or not token:
        flash("Enter both a user id and your token.", "error")
        return redirect(url_for("admin_login"))
    row = get_db().execute(
        "SELECT user_id, is_admin FROM users "
        " WHERE user_id = ? AND auth_secret_hash = ?",
        (user_id, hash_secret(token))
    ).fetchone()
    if not row:
        flash("Invalid user id or token.", "error")
        return redirect(url_for("admin_login"))
    if not row["is_admin"]:
        flash("That user is not an admin. Run "
              "`python sync_server.py grant-admin "
              f"{user_id}` on the server.", "error")
        return redirect(url_for("admin_login"))
    # Open-redirect defence: only honour next= if it's a relative admin path.
    target = next_url if next_url.startswith("/admin") else url_for("admin_dashboard")
    resp = redirect(target)
    # Stateless cookies — primary auth path going forward.
    _issue_admin_session(resp, row["user_id"])
    # Legacy Flask session set in parallel for the v1.1.12 transition;
    # safe to delete this line once we're sure the cookie path works.
    session["admin_user"] = row["user_id"]
    flash(f"Signed in as {row['user_id']}.", "ok")
    return resp


@app.post("/admin/logout")
def admin_logout():
    session.pop("admin_user", None)
    session.pop("csrf", None)
    if _is_htmx():
        # In the nav-shell flow there's no #admin-content to swap into
        # once we've nuked the session — full-window navigate to login.
        resp = make_response("", 200)
        resp.headers["HX-Redirect"] = url_for("admin_login")
        _clear_admin_session(resp)
        return resp
    flash("Signed out.", "ok")
    resp = redirect(url_for("admin_login"))
    _clear_admin_session(resp)
    return resp


def _dashboard_context() -> dict:
    """Build the dashboard's template context.

    Extracted so both the full-page view and the htmx partial endpoints
    can reuse the exact same data — no SQL drift between the initial
    render and the auto-refresh tick.
    """
    db = get_db()
    # Apply lazy transitions so the dashboard shows truth, not stale state.
    for (wid,) in db.execute("SELECT world_id FROM worlds").fetchall():
        _lazy_transition(db, wid)
    worlds = db.execute(
        "SELECT world_id, display_name, current_version, state, "
        "       lease_owner_display_name, lease_expires_at, "
        "       recovery_owner_display, recovery_started_at "
        "  FROM worlds ORDER BY display_name"
    ).fetchall()
    now = now_seconds()
    pending_invites_count = db.execute(
        "SELECT COUNT(*) FROM world_invites "
        " WHERE redeemed_at IS NULL AND expires_at > ?",
        (now,)
    ).fetchone()[0]
    summary = {
        "world_count": len(worlds),
        "version_count": db.execute(
            "SELECT COUNT(*) FROM world_versions").fetchone()[0],
        "user_count": db.execute(
            "SELECT COUNT(*) FROM users").fetchone()[0],
        "leased": sum(1 for w in worlds if w["state"] == "LEASED"),
        "dirty": sum(1 for w in worlds if w["state"] == "DIRTY"),
        "pending_invites": pending_invites_count,
    }
    # Per-world storage breakdown: sum total_size_bytes from world_versions.
    # Note: total_size_bytes is the sum of referenced object sizes for a
    # version. Objects are dedup'd across versions on disk, so summing all
    # versions over-counts shared content — fine as a "logical size"
    # signal for the dashboard, not a disk-usage report.
    size_rows = db.execute(
        "SELECT world_id, COALESCE(SUM(total_size_bytes), 0) AS total "
        "  FROM world_versions GROUP BY world_id"
    ).fetchall()
    world_sizes = {r["world_id"]: r["total"] for r in size_rows}
    top_worlds = sorted(((w["display_name"], w["world_id"],
                          world_sizes.get(w["world_id"], 0))
                         for w in worlds),
                        key=lambda x: -x[2])[:5]
    storage = _storage_stats(db)
    storage["versions_bytes"] = sum(world_sizes.values())  # legacy alias used by template

    # "Right now" — rows for currently-leased worlds with the player,
    # autosave timestamp, and lease-expiry countdown. Drives the
    # live-feel widget at the top of the dashboard.
    live_now = db.execute(
        "SELECT world_id, display_name, current_version, lease_owner_display_name, "
        "       lease_owner_account, lease_expires_at, "
        "       checkpoint_at, checkpoint_by, checkpoint_manifest_hash "
        "  FROM worlds "
        " WHERE state IN ('LEASED', 'UPLOADING', 'COMMITTING') "
        " ORDER BY lease_expires_at"
    ).fetchall()

    # Last commit time across all worlds — handy 'is anything happening
    # at all' signal in the headline strip.
    last_commit_row = db.execute(
        "SELECT MAX(created_at) AS at FROM world_versions"
    ).fetchone()
    last_commit_at = last_commit_row["at"] if last_commit_row else None

    backup = _backup_status()
    perf_slowest = profiler.slowest(limit=8, since_seconds=3600)
    perf_routes = profiler.aggregates(window_seconds=3600)[:10]
    return dict(summary=summary, storage=storage, worlds=worlds,
                top_worlds=top_worlds, live_now=live_now,
                last_commit_at=last_commit_at,
                backup=backup,
                perf_slowest=perf_slowest,
                perf_routes=perf_routes,
                perf_enabled=profiler.enabled,
                server_now=now_seconds(),
                # _gc_progress.html is included by dashboard.html and
                # consults gc.state to decide whether to render the bar.
                # Without this key the full-page render crashes on the
                # template's `{% if gc.state == 'running' %}` check —
                # the partial endpoint provides its own gc kwarg so this
                # latent bug went unnoticed in v1.1.7.
                gc=_gc_status_snapshot())


def _no_store(resp):
    """Stamp a fragment response so the browser refetches on every htmx tick
    instead of serving stale cached HTML."""
    resp.headers["Cache-Control"] = "no-store"
    return resp


@app.get("/admin")
@app.get("/admin/")
@admin_required
def admin_dashboard():
    return render_template("dashboard.html", **_dashboard_context())


@app.get("/admin/_partials/dashboard")
@admin_required
def admin_partial_dashboard():
    """htmx target for the Dashboard nav link. Returns the full
    dashboard content fragment (which itself contains live-polling
    sub-fragments), and stamps the response with setTitle +
    setActiveNav so base.html can update the chrome."""
    resp = _no_store(make_response(render_template(
        "_dashboard_content.html", **_dashboard_context())))
    return set_page_meta(resp, "Dashboard — Shared World Admin",
                         active_nav="dashboard")


@app.get("/admin/_partials/dashboard/top")
@admin_required
def admin_partial_dashboard_top():
    """htmx target: headline strip + 'right now' + card grid.

    Re-rendered on the dashboard's 15s tick. Returns just the fragment;
    htmx swaps it into the existing DOM, no full-page reload."""
    return _no_store(make_response(render_template(
        "_dashboard_top.html", **_dashboard_context())))


@app.get("/admin/_partials/dashboard/worlds")
@admin_required
def admin_partial_dashboard_worlds():
    """htmx target: worlds table on the dashboard."""
    return _no_store(make_response(render_template(
        "_dashboard_worlds.html", **_dashboard_context())))


@app.get("/admin/_partials/gc/progress")
@admin_required
def admin_partial_gc_progress():
    """htmx target: GC progress bar. Returns the bar markup while a sweep
    is running, an empty (but still htmx-armed) shell when idle. The
    shell keeps polling so the bar appears within ~2s of GC starting."""
    return _no_store(make_response(render_template(
        "_gc_progress.html", gc=_gc_status_snapshot())))


_BACKUP_STATUS_CACHE: tuple[float, dict | None] | None = None
_BACKUP_STATUS_TTL = 30.0


def _backup_status() -> dict | None:
    """Cache-wrapped: walk the backups dir at most every 30s, regardless
    of how often the dashboard refreshes. On a Pi SD card with v1.1.5's
    pre-share zips piling up, rglob is unbounded — without this every
    dashboard render paid the full walk."""
    global _BACKUP_STATUS_CACHE
    now_mono = time.time()
    cached = _BACKUP_STATUS_CACHE
    if cached is not None and (now_mono - cached[0]) < _BACKUP_STATUS_TTL:
        return cached[1]
    result = _backup_status_uncached()
    _BACKUP_STATUS_CACHE = (now_mono, result)
    return result


def _backup_status_uncached() -> dict | None:
    """Find the most recent file under <data_dir>/../backups/ and report
    its age and size. Returns None when no backups directory exists yet
    (typical for the dev-mode setup; the Pi cron creates it daily)."""
    backup_root = DATA_DIR.parent / "backups"
    if not backup_root.exists() or not backup_root.is_dir():
        return None
    newest = None
    newest_mtime = -1.0
    try:
        for entry in backup_root.rglob("*"):
            if not entry.is_file():
                continue
            try:
                m = entry.stat().st_mtime
            except OSError:
                continue
            if m > newest_mtime:
                newest_mtime = m
                newest = entry
    except OSError:
        return None
    if newest is None:
        return {"present": False}
    try:
        size = newest.stat().st_size
    except OSError:
        size = 0
    return {
        "present": True,
        "path": str(newest.relative_to(backup_root)),
        "size_bytes": size,
        "modified_at": int(newest_mtime),
    }


def _world_detail_context(world_id, fresh_invite=None):
    """Build the world-detail template context.

    Shared by the full-page view, the htmx content-swap responses fired
    by every action endpoint, and the live-poll fragment route. Single
    source of truth — actions can't render a view of the world that
    disagrees with what a manual refresh would show."""
    db = get_db()
    _lazy_transition(db, world_id)
    world = db.execute(
        "SELECT * FROM worlds WHERE world_id = ?", (world_id,)
    ).fetchone()
    if world is None:
        abort(404)
    version_rows = db.execute(
        "SELECT version, manifest_hash, created_by, created_at, total_size_bytes, pinned "
        "  FROM world_versions WHERE world_id = ? ORDER BY version ASC",
        (world_id,)
    ).fetchall()

    # Per-version delta: objects (and bytes) that this version's manifest
    # references but no earlier version of this world did. Captures the
    # actual "new content" introduced by each commit.
    versions = []
    seen_hashes: set[str] = set()
    for v in version_rows:
        # v1.1.2: read referenced hashes from the per-manifest cache
        # (JSON-backed) instead of the dropped manifest_objects table.
        ref_hashes = _object_hashes_for_display(v["manifest_hash"])
        new_hashes = ref_hashes - seen_hashes
        # Look up sizes for just the *new* hashes in one chunked IN —
        # versions only introduce a fraction of the world per commit,
        # so this is cheap.
        new_bytes = 0
        if new_hashes:
            new_list = list(new_hashes)
            for i in range(0, len(new_list), 500):
                chunk = new_list[i:i+500]
                for row in db.execute(
                    f"SELECT size_bytes FROM storage_objects "
                    f"WHERE sha256 IN ({','.join('?' * len(chunk))})", chunk
                ).fetchall():
                    new_bytes += row[0] if row[0] is not None else 0
        versions.append({
            "version":           v["version"],
            "manifest_hash":     v["manifest_hash"],
            "created_by":        v["created_by"],
            "created_at":        v["created_at"],
            "total_size_bytes":  v["total_size_bytes"],
            "object_count":      len(ref_hashes),
            "new_objects":       len(new_hashes),
            "new_bytes":         new_bytes,
            "pinned":            bool(v["pinned"]),
        })
        seen_hashes |= ref_hashes
    versions.reverse()  # newest-first for the table

    events = db.execute(
        "SELECT event_id, actor_user_id, event_type, detail_json, created_at "
        "  FROM audit_events WHERE world_id = ? "
        " ORDER BY event_id ASC", (world_id,)
    ).fetchall()
    sessions = _group_events_into_sessions(events)

    acl_rows = db.execute(
        "SELECT a.user_id, a.role, a.granted_at, a.granted_by, u.display_name, u.mod_api "
        "  FROM world_acl a LEFT JOIN users u ON u.user_id = a.user_id "
        " WHERE a.world_id = ? "
        " ORDER BY CASE a.role WHEN 'owner' THEN 0 ELSE 1 END, a.user_id",
        (world_id,)
    ).fetchall()
    granted_user_ids = {r["user_id"] for r in acl_rows}
    grantable_users = db.execute(
        "SELECT user_id, display_name FROM users ORDER BY user_id"
    ).fetchall()
    grantable_users = [r for r in grantable_users if r["user_id"] not in granted_user_ids]

    # Pending (un-redeemed, un-expired) invites for this world. We never
    # show the plain code — only metadata. The code is shown once at
    # creation time via the flash flow below.
    now = now_seconds()
    # LEFT JOIN against users so the dashboard can render the inviter /
    # redeemer's display name; falls back to the raw user_id when the
    # row was created with a synthetic actor (e.g. dev mode's "(dev)").
    pending_invites = db.execute(
        "SELECT i.code_hash, i.created_by, i.created_at, i.expires_at, "
        "       u.display_name AS created_by_display "
        "  FROM world_invites i "
        "  LEFT JOIN users u ON u.user_id = i.created_by "
        " WHERE i.world_id = ? AND i.redeemed_at IS NULL AND i.expires_at > ? "
        " ORDER BY i.created_at DESC",
        (world_id, now)
    ).fetchall()
    recent_redeemed = db.execute(
        "SELECT i.code_hash, i.created_by, i.redeemed_by, i.redeemed_at, "
        "       uc.display_name AS created_by_display, "
        "       ur.display_name AS redeemed_by_display "
        "  FROM world_invites i "
        "  LEFT JOIN users uc ON uc.user_id = i.created_by "
        "  LEFT JOIN users ur ON ur.user_id = i.redeemed_by "
        " WHERE i.world_id = ? AND i.redeemed_at IS NOT NULL "
        " ORDER BY i.redeemed_at DESC LIMIT 10",
        (world_id,)
    ).fetchall()

    # Show-once for the fresh invite code: callers can either pass it
    # explicitly (htmx invite-create response), or we look in the session
    # (legacy redirect-then-render flow). Either way, the code only
    # surfaces once and isn't persisted anywhere.
    if fresh_invite is None:
        fresh_invite = session.pop("fresh_invite_" + world_id, None)

    needs = _world_needs_json(db, world_id)
    return dict(world=world, versions=versions,
                needs=json.loads(needs) if needs else None,
                world_api=_api_of(needs), api_mod=_mod_for(_api_of(needs)),
                can_update=_api_of(needs) < WORLD_APIS[-1],
                newest_world_api=WORLD_APIS[-1],
                sessions=sessions, events=events,
                acl=acl_rows, grantable_users=grantable_users,
                pending_invites=pending_invites,
                recent_redeemed=recent_redeemed,
                fresh_invite=fresh_invite,
                server_now=now)


def _world_detail_swap(world_id, toast_level=None, toast_msg=None,
                       fresh_invite=None):
    """Build an htmx response that swaps in the freshly-rendered world
    detail content + optionally fires a toast.

    Every action endpoint on this page funnels through here, so the UI
    state after an action is exactly what a manual refresh would show."""
    ctx = _world_detail_context(world_id, fresh_invite=fresh_invite)
    resp = _no_store(make_response(render_template(
        "_world_detail_content.html", **ctx)))
    if toast_level and toast_msg:
        trigger_toast(resp, toast_level, toast_msg)
    return resp


def _action_response(world_id, level, msg, fresh_invite=None):
    """Universal post-action response for world-detail forms.

    htmx caller   -> 200 + freshly-rendered content fragment + toast.
    Legacy caller -> 302 to the world detail page + Flask flash().

    Both call sites go through here; the per-action handlers stay tiny."""
    if _is_htmx():
        return _world_detail_swap(world_id, level, msg, fresh_invite=fresh_invite)
    if msg:
        flash(msg, level or "ok")
    return redirect(url_for("admin_world_detail", world_id=world_id))


@app.get("/admin/worlds/<world_id>")
@admin_required
def admin_world_detail(world_id):
    ctx = _world_detail_context(world_id)
    return render_template("world_detail.html", **ctx)


@app.get("/admin/worlds/<world_id>/_partials/content")
@admin_required
def admin_partial_world_detail_content(world_id):
    """htmx target: the entire world-detail content block.

    Used as the live-poll source for the lease state strip (the section
    wrapper carries hx-get pointing here) and as a generic 'refresh
    everything' target if any action needs it."""
    ctx = _world_detail_context(world_id)
    return _no_store(make_response(render_template(
        "_world_detail_content.html", **ctx)))


# Event types that close a session.
_SESSION_END_TYPES = {
    "commit",                          # clean Save & Quit
    "lease_released_explicit",         # client released without committing
    "lease_expired_to_dirty",          # network drop / crash
    "lease_force_released_by_admin",   # admin override
}

# Audit-log event types that belong inside an open session.
_SESSION_INNER_TYPES = {
    "checkpoint",
    "lease_renewed",  # currently not emitted, future-proof
}


def _group_events_into_sessions(events) -> list[dict]:
    """Walk a world's audit events in chronological order and group them
    into sessions. A session opens on lease_acquired and closes on one
    of {@code _SESSION_END_TYPES}. Returns newest-first."""
    sessions: list[dict] = []
    current: dict | None = None

    def open_session(ev) -> dict:
        detail = {}
        if ev["detail_json"]:
            try: detail = json.loads(ev["detail_json"])
            except json.JSONDecodeError: pass
        return {
            "actor": ev["actor_user_id"] or "?",
            "started_at": ev["created_at"],
            "started_base_version": detail.get("base_version"),
            "recovery": bool(detail.get("recovery")),
            "inner": [],
            "ended_at": None,
            "end_type": None,
            "end_detail": {},
        }

    for ev in events:
        et = ev["event_type"]
        if et == "lease_acquired":
            # If a previous session never closed (e.g. mid-run on a worker
            # that crashed before we ever wrote a closing event), seal it
            # as 'orphaned' so the new lease shows up cleanly.
            if current is not None:
                current["ended_at"] = ev["created_at"]
                current["end_type"] = "orphaned"
                sessions.append(current)
            current = open_session(ev)
        elif et in _SESSION_INNER_TYPES and current is not None:
            detail = {}
            if ev["detail_json"]:
                try: detail = json.loads(ev["detail_json"])
                except json.JSONDecodeError: pass
            current["inner"].append({
                "type": et, "at": ev["created_at"], "detail": detail,
            })
        elif et in _SESSION_END_TYPES:
            detail = {}
            if ev["detail_json"]:
                try: detail = json.loads(ev["detail_json"])
                except json.JSONDecodeError: pass
            if current is not None:
                current["ended_at"] = ev["created_at"]
                current["end_type"] = et
                current["end_detail"] = detail
                sessions.append(current)
                current = None
            else:
                # Standalone end event with no opener — treat as a one-off
                # admin action (e.g. checkpoint_promoted on a long-dead
                # session). Surface it so it isn't silently dropped.
                sessions.append({
                    "actor": ev["actor_user_id"] or "?",
                    "started_at": ev["created_at"],
                    "started_base_version": None,
                    "recovery": False,
                    "inner": [],
                    "ended_at": ev["created_at"],
                    "end_type": et,
                    "end_detail": detail,
                })
        # Events outside this taxonomy (world_created, world_deleted,
        # checkpoint_promoted, recovery_*, versions_pruned, object_gc, ...)
        # are intentionally not session-bound — they live in the raw audit
        # tail at the bottom of the page.

    if current is not None:
        # Session still open at "now" — that's the current lease holder.
        sessions.append(current)
    sessions.reverse()
    return sessions


@app.post("/admin/worlds/<world_id>/release-lease")
@admin_required
def admin_force_release(world_id):
    """Admin override: drop a stuck LEASED/UPLOADING world to AVAILABLE
    without waiting for the lease to expire. Symmetric with
    {@code clear-recovery} for the DIRTY case."""
    db = get_db()
    row = db.execute("SELECT state, lease_owner_account FROM worlds WHERE world_id = ?",
                     (world_id,)).fetchone()
    if row is None:
        abort(404)
    cur = db.execute(
        "UPDATE worlds "
        "   SET state='AVAILABLE', lease_owner_account=NULL, "
        "       lease_owner_display_name=NULL, lease_token_hash=NULL, "
        "       lease_expires_at=NULL, agreed_heartbeat_seconds=NULL, "
        "       agreed_lease_seconds=NULL, updated_at=? "
        " WHERE world_id = ? AND state IN ('LEASED', 'UPLOADING')",
        (now_seconds(), world_id))
    if cur.rowcount == 1:
        write_audit(db, world_id, g.admin_user["user_id"],
                    "lease_force_released_by_admin",
                    {"prior_owner": row["lease_owner_account"]})
        return _action_response(world_id, "ok",
                                "Lease force-released. World is now AVAILABLE.")
    return _action_response(world_id, "error",
                            f"World is not currently leased (state={row['state']}).")


@app.post("/admin/worlds/<world_id>/rollback")
@admin_required
def admin_rollback(world_id):
    """Publish a prior version's manifest as the new current version.

    Rollback never rewrites history — the rolled-back state appears as
    a fresh version row pointing at the older manifest. A "wrong
    rollback" is itself just another rollback away. Manifests are
    content-addressed so no files are copied: we just write a new
    world_versions row referencing the same manifest hash.
    """
    try:
        target_version = int(request.form.get("target_version") or 0)
    except ValueError:
        return _action_response(world_id, "error", "Invalid target version.")
    if target_version <= 0:
        return _action_response(world_id, "error", "Pick a version to roll back to.")

    db = get_db()
    db.execute("BEGIN IMMEDIATE")
    try:
        world = db.execute("SELECT * FROM worlds WHERE world_id = ?", (world_id,)).fetchone()
        if world is None:
            abort(404)
        if world["state"] != "AVAILABLE":
            db.execute("ROLLBACK")
            return _action_response(
                world_id, "error",
                f"World must be AVAILABLE to roll back (currently {world['state']}). "
                f"Force-release first if you really mean to.")
        if target_version == world["current_version"]:
            db.execute("ROLLBACK")
            return _action_response(world_id, "error", f"Already at v{target_version}.")
        target = db.execute(
            "SELECT manifest_hash, total_size_bytes, needs_json FROM world_versions "
            " WHERE world_id = ? AND version = ?", (world_id, target_version)
        ).fetchone()
        if target is None:
            db.execute("ROLLBACK")
            return _action_response(world_id, "error", f"No such version: v{target_version}")

        new_version = world["current_version"] + 1
        now = now_seconds()
        db.execute(
            "INSERT INTO world_versions (world_id, version, manifest_hash, created_by, "
            "                            created_at, total_size_bytes, parent_version, notes, "
            "                            needs_json) "
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (world_id, new_version, target["manifest_hash"], g.admin_user["user_id"],
             now, target["total_size_bytes"], world["current_version"],
             f"rollback to v{target_version}", target["needs_json"]))
        db.execute(
            "UPDATE worlds SET current_version = ?, current_manifest_hash = ?, updated_at = ? "
            " WHERE world_id = ?",
            (new_version, target["manifest_hash"], now, world_id))
        write_audit(db, world_id, g.admin_user["user_id"], "rollback",
                    {"from_version": world["current_version"],
                     "to_version": target_version,
                     "as_version": new_version})
        db.execute("COMMIT")
    except Exception:
        db.execute("ROLLBACK")
        raise

    try:
        _prune_old_versions(world_id, RETAIN_VERSIONS)
    except Exception as e:
        logging.warning("retention after rollback failed for %s: %s", world_id, e)

    if AUTO_GC_AFTER_COMMIT:
        try:
            _gc_objects_and_manifests(db)
        except Exception as e:
            logging.warning("auto-gc after rollback failed: %s", e)

    return _action_response(world_id, "ok",
                            f"Rolled back to v{target_version} — published as v{new_version}.")


@app.post("/admin/worlds/<world_id>/delete")
@admin_required
def admin_delete_world(world_id):
    """Hard-delete a world: the worlds row and every world_versions row.
    Objects and manifests stay on disk — they're content-addressed, so a
    later GC sweep reclaims any no longer referenced. Audit events are
    deliberately preserved so the history of "this world existed and was
    deleted by X at Y" survives the deletion itself."""
    db = get_db()
    confirm = (request.form.get("confirm_name") or "").strip()
    # One transaction, so nobody can claim or save the world halfway through.
    db.execute("BEGIN IMMEDIATE")
    try:
        world = db.execute("SELECT * FROM worlds WHERE world_id = ?", (world_id,)).fetchone()
        if world is None:
            abort(404)
        refusal = None
        if world["state"] in ("LEASED", "UPLOADING", "COMMITTING"):
            refusal = f"World is {world['state']}; force-release first."
        elif confirm != world["display_name"]:
            refusal = "Confirmation didn't match — type the world's exact display name."
        if refusal is None:
            db.execute("DELETE FROM world_versions WHERE world_id = ?", (world_id,))
            db.execute("DELETE FROM worlds WHERE world_id = ?", (world_id,))
            write_audit(db, None, g.admin_user["user_id"], "world_deleted",
                        {"world_id": world_id, "display_name": world["display_name"],
                         "deleted_version_count": world["current_version"]})
        db.execute("COMMIT")
    except Exception:
        db.execute("ROLLBACK")
        raise
    if refusal is not None:
        return _action_response(world_id, "error", refusal)

    # World deletion orphans every manifest and object the world owned.
    # On a chunk-aware save that's tens of thousands of objects to unlink;
    # GC inline would freeze the dashboard for minutes on a Pi SD card.
    # Background-thread it (same pattern as post-commit GC). The worlds
    # row is already deleted above, so the dashboard reflects the
    # deletion immediately; "Live on disk" lags by one refresh.
    if AUTO_GC_AFTER_COMMIT:
        threading.Thread(
            target=_gc_in_background,
            args=(world_id, world["current_version"]),
            name="delete-gc",
            daemon=True,
        ).start()

    msg = f"Deleted world '{world['display_name']}' and all its versions."
    if _is_htmx():
        # World no longer exists; can't swap world-detail content back in.
        # HX-Redirect navigates the browser to the dashboard, where the
        # toast appears thanks to a session-flash fallback (the redirect
        # is a full page-load on the browser side, so flash works).
        flash(msg, "ok")
        resp = make_response("", 200)
        resp.headers["HX-Redirect"] = url_for("admin_dashboard")
        return resp
    flash(msg, "ok")
    return redirect(url_for("admin_dashboard"))


def _config_context():
    return dict(config={
        "DATA_DIR":           str(DATA_DIR),
        "DB_PATH":            str(DB_PATH),
        "OBJECTS_DIR":        str(OBJECTS_DIR),
        "MANIFESTS_DIR":      str(MANIFESTS_DIR),
        "MAX_OBJECT_BYTES":   MAX_OBJECT_BYTES,
        "UPLOAD_CHUNK_BYTES": UPLOAD_CHUNK_BYTES,
        "RETAIN_VERSIONS":    RETAIN_VERSIONS,
        "PROFILE":            f"{TUNING.profile} ({TUNING.reason})",
        "THREADS":            TUNING.threads,
        "PARALLEL_TRANSFERS": TUNING.parallel_transfers,
        "SAFE_WRITES":        TUNING.safe_writes,
    }, server_time=now_seconds(),
       auth_required=_any_users_registered(get_db()))


@app.get("/admin/config")
@admin_required
def admin_config():
    """Read-only view of the running server's runtime settings."""
    return render_template("config.html", **_config_context())


@app.get("/admin/_partials/config")
@admin_required
def admin_partial_config():
    resp = _no_store(make_response(render_template(
        "_config_content.html", **_config_context())))
    return set_page_meta(resp, "Config — Shared World Admin",
                         active_nav="config")


@app.post("/admin/worlds/<world_id>/promote-checkpoint")
@admin_required
def admin_promote_checkpoint(world_id):
    """Promote the world's stored checkpoint into a real published commit.

    Used when the lease holder went away without ever calling /commit and
    you want to keep the autosaved snapshot rather than abandon it (which
    is what 'Clear recovery' does). Requires the world to be DIRTY — if
    the holder is still playing, this would race their next checkpoint.

    Atomically:
      - inserts a new world_versions row referencing the checkpoint manifest
      - bumps current_version + current_manifest_hash to that manifest
      - clears DIRTY state + checkpoint pointer
      - audit 'checkpoint_promoted'
    """
    db = get_db()
    db.execute("BEGIN IMMEDIATE")
    try:
        world = db.execute("SELECT * FROM worlds WHERE world_id = ?", (world_id,)).fetchone()
        if world is None:
            abort(404)
        if world["state"] != "DIRTY":
            db.execute("ROLLBACK")
            return _action_response(
                world_id, "error",
                f"World must be DIRTY to promote a checkpoint "
                f"(currently {world['state']}).")
        manifest_hash = world["checkpoint_manifest_hash"]
        if not manifest_hash:
            db.execute("ROLLBACK")
            return _action_response(
                world_id, "error",
                "No checkpoint to promote — the dirty owner never autosaved.")
        manifest_row = db.execute(
            "SELECT size_bytes FROM manifests WHERE hash = ?", (manifest_hash,)
        ).fetchone()
        if manifest_row is None:
            # Shouldn't happen — checkpoint pointer should always reference
            # a stored manifest. Belt-and-braces: refuse rather than insert
            # a dangling world_versions row.
            db.execute("ROLLBACK")
            return _action_response(
                world_id, "error",
                "Checkpoint manifest missing from storage (corrupted state).")

        new_version = world["current_version"] + 1
        now = now_seconds()
        db.execute(
            "INSERT INTO world_versions (world_id, version, manifest_hash, "
            "                            created_by, created_at, total_size_bytes, "
            "                            parent_version, notes, needs_json) "
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (world_id, new_version, manifest_hash,
             g.admin_user["user_id"], now,
             manifest_row["size_bytes"], world["current_version"],
             f"promoted from autosave by {world['checkpoint_by'] or '?'}",
             world["lease_needs_json"] or _world_needs_json(db, world_id)),
        )
        db.execute(
            "UPDATE worlds "
            "   SET current_version = ?, current_manifest_hash = ?, "
            "       state = 'AVAILABLE', "
            "       recovery_owner_account = NULL, "
            "       recovery_owner_display = NULL, "
            "       recovery_started_at = NULL, "
            "       dirty_expires_at = NULL, "
            "       checkpoint_manifest_hash = NULL, "
            "       checkpoint_at = NULL, "
            "       checkpoint_by = NULL, "
            "       updated_at = ? "
            " WHERE world_id = ?",
            (new_version, manifest_hash, now, world_id),
        )
        write_audit(db, world_id, g.admin_user["user_id"], "checkpoint_promoted",
                    {"new_version": new_version,
                     "manifest_hash": manifest_hash,
                     "from_owner": world["checkpoint_by"]})
        db.execute("COMMIT")
    except Exception:
        db.execute("ROLLBACK")
        raise

    return _action_response(
        world_id, "ok",
        f"Promoted checkpoint to v{new_version}. "
        f"The dirty owner's post-autosave local changes are lost.")


@app.post("/admin/worlds/<world_id>/clear-recovery")
@admin_required
def admin_clear_recovery(world_id):
    """Force-clear a DIRTY world to AVAILABLE, abandoning both the
    holder's local-only changes AND any unpromoted checkpoint. The
    world's current_version stays at whatever the last real /commit
    set it to. Use 'Promote checkpoint' instead if you want to keep
    the autosaved snapshot."""
    db = get_db()
    cur = db.execute(
        "UPDATE worlds "
        "   SET state = 'AVAILABLE', "
        "       recovery_owner_account = NULL, "
        "       recovery_owner_display = NULL, "
        "       recovery_started_at = NULL, "
        "       dirty_expires_at = NULL, "
        "       checkpoint_manifest_hash = NULL, "
        "       checkpoint_at = NULL, "
        "       checkpoint_by = NULL, "
        "       updated_at = ? "
        " WHERE world_id = ? AND state = 'DIRTY'",
        (now_seconds(), world_id)
    )
    if cur.rowcount == 1:
        write_audit(db, world_id, g.admin_user["user_id"],
                    "recovery_force_cleared_by_admin")
        return _action_response(world_id, "ok",
                                "Recovery cleared. World is now AVAILABLE.")
    return _action_response(world_id, "error", "World is not in DIRTY state.")


@app.post("/admin/worlds/<world_id>/acl/grant")
@admin_required
def admin_acl_grant(world_id):
    """Grant a user the 'player' role on this world. Idempotent: regrant
    refreshes granted_at/granted_by but doesn't downgrade an existing owner."""
    user_id = (request.form.get("user_id") or "").strip()
    if not user_id:
        return _action_response(world_id, "error", "Pick a user to grant access.")
    db = get_db()
    if db.execute("SELECT 1 FROM worlds WHERE world_id = ?", (world_id,)).fetchone() is None:
        abort(404)
    if db.execute("SELECT 1 FROM users WHERE user_id = ?", (user_id,)).fetchone() is None:
        return _action_response(world_id, "error", f"User '{user_id}' does not exist.")
    db.execute(
        "INSERT INTO world_acl (world_id, user_id, role, granted_at, granted_by) "
        "VALUES (?, ?, 'player', ?, ?) "
        "ON CONFLICT(world_id, user_id) DO UPDATE SET granted_at = excluded.granted_at, "
        "                                              granted_by = excluded.granted_by",
        (world_id, user_id, now_seconds(), g.admin_user["user_id"]),
    )
    write_audit(db, world_id, g.admin_user["user_id"], "acl_granted",
                {"user_id": user_id, "role": "player"})
    return _action_response(world_id, "ok",
                            f"Granted '{user_id}' access to this world.")


@app.post("/admin/worlds/<world_id>/acl/revoke")
@admin_required
def admin_acl_revoke(world_id):
    """Revoke a user's access. The owner row cannot be revoked from the
    dashboard — that would orphan the world. Admins who really need to
    reassign ownership can do so directly in the DB."""
    user_id = (request.form.get("user_id") or "").strip()
    if not user_id:
        return _action_response(world_id, None, None)
    db = get_db()
    row = db.execute(
        "SELECT role FROM world_acl WHERE world_id = ? AND user_id = ?",
        (world_id, user_id)
    ).fetchone()
    if row is None:
        return _action_response(world_id, "error",
                                f"User '{user_id}' had no access to revoke.")
    if row["role"] == "owner":
        return _action_response(
            world_id, "error",
            "Cannot revoke the world owner. Reassign ownership first.")
    db.execute("DELETE FROM world_acl WHERE world_id = ? AND user_id = ?",
               (world_id, user_id))
    write_audit(db, world_id, g.admin_user["user_id"], "acl_revoked",
                {"user_id": user_id, "role": row["role"]})
    return _action_response(world_id, "ok", f"Revoked '{user_id}'.")


@app.post("/admin/worlds/<world_id>/invites/create")
@admin_required
def admin_invite_create(world_id):
    """Mint a new invite code from the dashboard. The plain code is stashed
    in the session for one render so the redirect-to-detail can show it
    once, then it's gone."""
    db = get_db()
    if db.execute("SELECT 1 FROM worlds WHERE world_id = ?", (world_id,)).fetchone() is None:
        abort(404)
    now = now_seconds()
    code = _generate_unique_invite_code(db, now)
    code_hash = _hash_invite_code(code)
    expires = now + INVITE_TTL_SECONDS
    db.execute("BEGIN IMMEDIATE")
    try:
        db.execute(
            "DELETE FROM world_invites "
            " WHERE world_id = ? AND redeemed_at IS NULL", (world_id,))
        db.execute(
            "INSERT INTO world_invites (code_hash, world_id, created_by, "
            "                           created_at, expires_at) "
            "VALUES (?, ?, ?, ?, ?)",
            (code_hash, world_id, g.admin_user["user_id"], now, expires))
        write_audit(db, world_id, g.admin_user["user_id"], "invite_created",
                    {"expires_at": expires, "via": "dashboard"})
        db.execute("COMMIT")
    except Exception:
        db.execute("ROLLBACK")
        raise
    fresh = {"code": code, "expires_at": expires}
    if _is_htmx():
        # Hand the code directly to the render path; no session round-trip.
        return _world_detail_swap(world_id, fresh_invite=fresh)
    # Legacy redirect: stash in session for the GET handler to pop.
    session["fresh_invite_" + world_id] = fresh
    return redirect(url_for("admin_world_detail", world_id=world_id))


@app.post("/admin/worlds/<world_id>/invites/revoke")
@admin_required
def admin_invite_revoke(world_id):
    """Delete a pending (un-redeemed) invite by its code_hash. The hash is
    used so the URL never carries the plain code."""
    code_hash = (request.form.get("code_hash") or "").strip()
    if not code_hash:
        return _action_response(world_id, None, None)
    db = get_db()
    row = db.execute(
        "SELECT 1 FROM world_invites "
        " WHERE code_hash = ? AND world_id = ? AND redeemed_at IS NULL",
        (code_hash, world_id)).fetchone()
    if row is None:
        return _action_response(world_id, "error",
                                "That invite is no longer pending.")
    db.execute(
        "DELETE FROM world_invites WHERE code_hash = ? AND world_id = ?",
        (code_hash, world_id))
    write_audit(db, world_id, g.admin_user["user_id"], "invite_revoked",
                {"code_hash_prefix": code_hash[:8]})
    return _action_response(world_id, "ok", "Invite revoked.")


@app.post("/admin/worlds/<world_id>/versions/<int:version>/pin")
@admin_required
def admin_pin_version(world_id, version):
    """Mark a version as pinned. Pinned versions are exempt from
    retention pruning, so they survive even after 50 more commits."""
    db = get_db()
    cur = db.execute(
        "UPDATE world_versions SET pinned = 1 WHERE world_id = ? AND version = ?",
        (world_id, version))
    if cur.rowcount == 0:
        return _action_response(world_id, "error", "Version not found.")
    write_audit(db, world_id, g.admin_user["user_id"], "version_pinned",
                {"version": version})
    return _action_response(world_id, "ok", f"Pinned v{version}.")


@app.post("/admin/worlds/<world_id>/versions/<int:version>/unpin")
@admin_required
def admin_unpin_version(world_id, version):
    """Clear the pinned flag. The version becomes eligible for
    retention pruning again the next time a commit lands."""
    db = get_db()
    cur = db.execute(
        "UPDATE world_versions SET pinned = 0 WHERE world_id = ? AND version = ?",
        (world_id, version))
    if cur.rowcount == 0:
        return _action_response(world_id, "error", "Version not found.")
    write_audit(db, world_id, g.admin_user["user_id"], "version_unpinned",
                {"version": version})
    return _action_response(world_id, "ok", f"Unpinned v{version}.")


def _users_context(fresh_token=None):
    """Template context for the users page. ``fresh_token`` (when set)
    is a {user_id, display, token, action} dict — surfaced inline in the
    swapped fragment so create/rotate responses can show the token once
    without sending the admin off to a separate page."""
    rows = get_db().execute(
        "SELECT user_id, display_name, is_admin, last_used_at, created_at "
        "  FROM users ORDER BY user_id"
    ).fetchall()
    return dict(users=rows, fresh_token=fresh_token)


def _users_response(level=None, msg=None, fresh_token=None):
    """Universal post-action response for the users page."""
    if _is_htmx():
        resp = _no_store(make_response(render_template(
            "_users_content.html", **_users_context(fresh_token=fresh_token))))
        if level and msg:
            trigger_toast(resp, level, msg)
        return resp
    if fresh_token is not None:
        # Legacy path keeps the old standalone token-shown page.
        return render_template("token_shown.html", **fresh_token)
    if msg:
        flash(msg, level or "ok")
    return redirect(url_for("admin_users"))


@app.get("/admin/users")
@admin_required
def admin_users():
    return render_template("users.html", **_users_context())


@app.get("/admin/_partials/users")
@admin_required
def admin_partial_users():
    """htmx target for the Users nav link. Returns the users content
    fragment + setTitle/setActiveNav triggers."""
    resp = _no_store(make_response(render_template(
        "_users_content.html", **_users_context())))
    return set_page_meta(resp, "Users — Shared World Admin",
                         active_nav="users")


@app.post("/admin/users/new")
@admin_required
def admin_users_create():
    user_id = (request.form.get("user_id") or "").strip()
    display = (request.form.get("display_name") or "").strip() or user_id
    is_admin = 1 if request.form.get("is_admin") else 0
    if not user_id:
        return _users_response("error", "user_id required")
    token = secrets.token_urlsafe(32)
    db = get_db()
    try:
        db.execute(
            "INSERT INTO users (user_id, display_name, auth_secret_hash, "
            "                   is_admin, created_at) "
            "VALUES (?, ?, ?, ?, ?)",
            (user_id, display, hash_secret(token), is_admin, now_seconds())
        )
    except sqlite3.IntegrityError:
        return _users_response("error", f"User '{user_id}' already exists.")
    write_audit(db, None, g.admin_user["user_id"], "user_created",
                {"user_id": user_id, "is_admin": bool(is_admin)})
    return _users_response(
        fresh_token=dict(user_id=user_id, display=display, token=token,
                         action="created"))


@app.post("/admin/users/<user_id>/rotate")
@admin_required
def admin_users_rotate(user_id):
    token = secrets.token_urlsafe(32)
    db = get_db()
    cur = db.execute(
        "UPDATE users SET auth_secret_hash = ? WHERE user_id = ?",
        (hash_secret(token), user_id)
    )
    if cur.rowcount != 1:
        return _users_response("error", f"No such user: {user_id}")
    write_audit(db, None, g.admin_user["user_id"], "user_token_rotated",
                {"user_id": user_id})
    display = db.execute("SELECT display_name FROM users WHERE user_id = ?",
                         (user_id,)).fetchone()["display_name"]
    return _users_response(
        fresh_token=dict(user_id=user_id, display=display, token=token,
                         action="rotated"))


@app.post("/admin/users/<user_id>/delete")
@admin_required
def admin_users_delete(user_id):
    if user_id == g.admin_user["user_id"]:
        return _users_response("error",
                               "You can't delete the user you're signed in as.")
    db = get_db()
    cur = db.execute("DELETE FROM users WHERE user_id = ?", (user_id,))
    if cur.rowcount == 0:
        return _users_response("error", f"No such user: {user_id}")
    write_audit(db, None, g.admin_user["user_id"], "user_deleted",
                {"user_id": user_id})
    return _users_response("ok", f"Deleted user '{user_id}'.")


@app.post("/admin/users/<user_id>/admin")
@admin_required
def admin_users_toggle_admin(user_id):
    if user_id == g.admin_user["user_id"]:
        return _users_response(
            "error",
            "You can't change your own admin flag from here. "
            "Use the CLI on the server.")
    grant = request.form.get("grant") == "1"
    db = get_db()
    cur = db.execute(
        "UPDATE users SET is_admin = ? WHERE user_id = ?",
        (1 if grant else 0, user_id)
    )
    if cur.rowcount == 0:
        return _users_response("error", f"No such user: {user_id}")
    write_audit(db, None, g.admin_user["user_id"],
                "user_admin_granted" if grant else "user_admin_revoked",
                {"user_id": user_id})
    return _users_response(
        "ok",
        f"{'Granted' if grant else 'Revoked'} admin for '{user_id}'.")


def _events_context():
    show_system = request.args.get("system") == "1"
    page = max(1, int(request.args.get("page", "1") or 1))
    per_page = 50
    where = "" if show_system else (
        "WHERE event_type NOT IN (" +
        ",".join("?" * len(_SYSTEM_EVENT_TYPES)) + ")")
    params = list(_SYSTEM_EVENT_TYPES) if not show_system else []
    rows = get_db().execute(
        f"SELECT event_id, world_id, actor_user_id, event_type, "
        f"       detail_json, created_at "
        f"  FROM audit_events {where} "
        f" ORDER BY event_id DESC LIMIT ? OFFSET ?",
        params + [per_page, (page - 1) * per_page]
    ).fetchall()
    return dict(events=rows, show_system=show_system, page=page,
                per_page=per_page, more=len(rows) == per_page)


@app.get("/admin/events")
@admin_required
def admin_events():
    return render_template("events.html", **_events_context())


@app.get("/admin/_partials/events")
@admin_required
def admin_partial_events():
    """htmx target: paginated audit-event list. Same query as the full
    page; htmx pagination links + the show/hide-system toggle swap this
    fragment in place. Stamps setTitle/setActiveNav for nav-shell."""
    resp = _no_store(make_response(render_template(
        "_events_content.html", **_events_context())))
    return set_page_meta(resp, "Events — Shared World Admin",
                         active_nav="events")


# ---------------------------------------------------------------------------
# Performance — request timing log
# ---------------------------------------------------------------------------

@app.get("/admin/api/perf")
@admin_required
def admin_api_perf():
    """JSON dump of recent request timings.

    Query params: limit (default 100, max 1000), before_id (cursor),
    route (filter), min_ms (only entries slower than N ms), since
    (unix seconds — only entries newer than this).
    """
    try:
        limit = max(1, min(1000, int(request.args.get("limit", "100"))))
    except ValueError:
        limit = 100
    before_id = request.args.get("before_id")
    try:
        before_id = int(before_id) if before_id else None
    except ValueError:
        before_id = None
    try:
        min_ms = float(request.args.get("min_ms", "0"))
    except ValueError:
        min_ms = 0.0
    try:
        since = float(request.args["since"]) if "since" in request.args else None
    except ValueError:
        since = None
    route = request.args.get("route") or None
    entries, next_before = profiler.query(
        limit=limit, before_id=before_id, route=route,
        min_ms=min_ms, since=since)
    return jsonify({
        "entries": entries,
        "next_before_id": next_before,
        "enabled": profiler.enabled,
    })


@app.get("/admin/api/perf/aggregates")
@admin_required
def admin_api_perf_aggregates():
    """Per-route p50/p95/p99/max counted from the in-memory ring buffer."""
    try:
        window = float(request.args.get("window", "3600"))
    except ValueError:
        window = 3600.0
    return jsonify({
        "window_seconds": window,
        "routes": profiler.aggregates(window_seconds=window),
        "enabled": profiler.enabled,
    })


# ---------------------------------------------------------------------------
# Entry point
# ---------------------------------------------------------------------------

def _lock_data_dir():
    """Claim the data folder for this process. Returns the open lock file, or
    None if another process has it. The lock ends with the process.

    The server remembers which objects are stored, and GC relies on locks
    inside the process, so nothing else may delete objects while it runs.
    """
    f = open(DATA_DIR / "server.lock", "a+b")
    try:
        if os.name == "nt":
            import msvcrt
            f.seek(0)
            msvcrt.locking(f.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except (BlockingIOError, PermissionError):
        f.close()
        return None
    except BaseException:
        f.close()
        raise
    return f


_DATA_DIR_LOCK = None


def _claim_data_dir() -> None:
    """Hold the data folder's lock until this process ends."""
    global _DATA_DIR_LOCK
    try:
        _DATA_DIR_LOCK = _lock_data_dir()
        if _DATA_DIR_LOCK is None:
            logging.warning("%s is in use by another server or a cleanup; "
                            "waiting for it to finish", DATA_DIR)
        while _DATA_DIR_LOCK is None:
            time.sleep(1)
            _DATA_DIR_LOCK = _lock_data_dir()
    except OSError as e:
        # Some network drives have no file locks. Don't refuse to start.
        logging.warning("could not lock %s: %s. Don't run gc-objects while the "
                        "server is up.", DATA_DIR, e)


def _prepare() -> None:
    """Create or upgrade the database and clean up after a crash. Must run
    before the first request."""
    ensure_storage()
    _claim_data_dir()
    init_db()
    startup_recovery()
    with sqlite3.connect(DB_PATH) as conn:
        has_users = conn.execute("SELECT 1 FROM users LIMIT 1").fetchone() is not None
    if not has_users:
        logging.warning(
            "No users registered — running in unauthenticated dev mode. "
            "Run `python sync_server.py create-user <id>` to enable bearer auth.")
    else:
        logging.info("Bearer auth enabled (users table populated).")


def _hold_database_open() -> sqlite3.Connection:
    """Keep SQLite's side files in place while the server runs.

    It deletes them when the last connection closes, and can't create them
    again on a full disk. Then even reading fails, so nobody could download
    a world, and players would lose their lease while playing.
    """
    conn = sqlite3.connect(DB_PATH, check_same_thread=False)
    conn.execute("PRAGMA journal_mode=WAL")
    # The files appear with the first read.
    conn.execute("SELECT COUNT(*) FROM worlds").fetchone()
    return conn


def _cli_serve(args) -> int:
    """Run the production server with the settings from tuning.py."""
    import waitress
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    _prepare()
    logging.info("Profile %s (%s): threads=%d parallel_transfers=%d safe_writes=%s",
                 TUNING.profile, TUNING.reason, TUNING.threads,
                 TUNING.parallel_transfers, TUNING.safe_writes)
    _database_open = _hold_database_open()  # noqa: F841 (kept until the server stops)
    waitress.serve(app, host=args.host, port=args.port, threads=TUNING.threads)
    return 0


def _cli_tune(_args) -> int:
    ensure_storage()
    print(tuning.report(TUNING, DATA_DIR))
    return 0


def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    # Optional --host / --port for the dev / integration-test launch. The
    # production deployment ignores these (it runs via waitress-serve
    # against the WSGI app directly) so the defaults preserve the
    # original behaviour for anyone still launching this way.
    parser = argparse.ArgumentParser(prog="sync_server", add_help=False)
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", default=5000, type=int)
    args, _ = parser.parse_known_args()
    _prepare()
    # use_reloader=False keeps Flask from forking a child watcher process,
    # so the integration-test harness can manage exactly one PID. Debug
    # output and the in-browser tracebacks still work for normal dev use.
    app.run(host=args.host, port=args.port, debug=True, use_reloader=False)


# ---------------------------------------------------------------------------
# Admin CLI: user management
# ---------------------------------------------------------------------------

def _cli_create_user(args) -> int:
    ensure_storage()
    init_db()
    token = secrets.token_urlsafe(32)
    display = args.display_name or args.user_id
    try:
        with sqlite3.connect(DB_PATH) as conn:
            conn.execute(
                "INSERT INTO users (user_id, display_name, auth_secret_hash, created_at) "
                "VALUES (?, ?, ?, ?)",
                (args.user_id, display, hash_secret(token), now_seconds()),
            )
    except sqlite3.IntegrityError:
        print(f"user '{args.user_id}' already exists", file=sys.stderr)
        return 1
    print(f"Created user '{args.user_id}' (display name: {display}).")
    print("Token — save this, it will not be shown again:")
    print(f"  {token}")
    return 0


def _cli_list_users(_args) -> int:
    ensure_storage()
    init_db()
    with sqlite3.connect(DB_PATH) as conn:
        rows = conn.execute(
            "SELECT user_id, display_name, created_at FROM users ORDER BY user_id"
        ).fetchall()
    if not rows:
        print("(no users registered — server is in dev mode)")
        return 0
    print(f"{'USER_ID':<20} {'DISPLAY':<20} CREATED")
    for uid, disp, created in rows:
        print(f"{uid:<20} {disp:<20} {time.strftime('%Y-%m-%d %H:%M:%S', time.localtime(created))}")
    return 0


def _cli_delete_user(args) -> int:
    ensure_storage()
    init_db()
    with sqlite3.connect(DB_PATH) as conn:
        cur = conn.execute("DELETE FROM users WHERE user_id = ?", (args.user_id,))
    if cur.rowcount == 0:
        print(f"no such user: {args.user_id}", file=sys.stderr)
        return 1
    print(f"deleted user '{args.user_id}' — their existing token no longer works.")
    return 0


def _cli_grant_admin(args) -> int:
    ensure_storage()
    init_db()
    with sqlite3.connect(DB_PATH) as conn:
        cur = conn.execute(
            "UPDATE users SET is_admin = 1 WHERE user_id = ?", (args.user_id,))
    if cur.rowcount != 1:
        print(f"no such user: {args.user_id}", file=sys.stderr)
        return 1
    print(f"granted admin to '{args.user_id}'. They can now sign in at /admin/login.")
    return 0


def _cli_revoke_admin(args) -> int:
    ensure_storage()
    init_db()
    with sqlite3.connect(DB_PATH) as conn:
        cur = conn.execute(
            "UPDATE users SET is_admin = 0 WHERE user_id = ?", (args.user_id,))
    if cur.rowcount != 1:
        print(f"no such user: {args.user_id}", file=sys.stderr)
        return 1
    print(f"revoked admin from '{args.user_id}'. Their dashboard session will be invalidated on next request.")
    return 0


def _copy_data(dest: Path) -> None:
    """Snapshot the database, then copy objects/ and manifests/ into ``dest``."""
    # The .backup API holds a brief read lock per page, so a live server can
    # keep serving while it runs.
    backup_db = dest / "shared_world.sqlite"
    print(f"backing up DB → {backup_db}")
    src = sqlite3.connect(DB_PATH)
    dst = sqlite3.connect(backup_db)
    with dst:
        src.backup(dst)
    dst.close(); src.close()

    def copy_if_there(source, target):
        try:
            shutil.copy2(source, target)
        except FileNotFoundError:
            pass  # cleaned up since the folder was listed

    for sub in ("objects", "manifests"):
        target = dest / sub
        source = DATA_DIR / sub
        if target.exists():
            shutil.rmtree(target)
        if source.exists():
            print(f"copying {sub}/ …")
            shutil.copytree(source, target, copy_function=copy_if_there,
                            ignore=shutil.ignore_patterns("*.tmp.*"))
        else:
            target.mkdir()


def _missing_from_backup(dest: Path) -> list[str]:
    """Files that the backed-up versions and autosaves need but ``dest`` lacks."""
    db = sqlite3.connect(dest / "shared_world.sqlite")
    try:
        needed = {h for (h,) in db.execute(
            "SELECT manifest_hash FROM world_versions "
            "UNION SELECT checkpoint_manifest_hash FROM worlds "
            "       WHERE checkpoint_manifest_hash IS NOT NULL")}
    finally:
        db.close()
    missing, objects = [], set()
    for h in needed:
        path = dest / _manifest_path(h).relative_to(DATA_DIR)
        try:
            objects |= _extract_object_hashes_from_manifest_doc(json.loads(path.read_bytes()))
        except (OSError, ValueError):
            missing.append(path.name)
    missing += [h for h in objects
                if not (dest / _object_path(h).relative_to(DATA_DIR)).exists()]
    return missing


def _cli_backup(args) -> int:
    """Snapshot the entire data directory to {@code args.dest}.

    Layout written:
        <dest>/shared_world.sqlite      — online SQLite backup (consistent)
        <dest>/objects/                 — content-addressed blobs
        <dest>/manifests/               — manifest JSON files
        <dest>/secret_key.bin           — Flask session signing key
        <dest>/MANIFEST.json            — backup metadata (timestamp, source, counts)

    Live-safe: SQLite's online backup API takes a consistent snapshot
    while the server is still running. Object / manifest files are
    content-addressed and immutable once written, so a plain copy is
    safe — a file that arrives after the backup starts simply isn't
    in the snapshot (the index row for it is also missing from the
    snapshotted DB, so the pair is consistent).

    GC can delete files while they are being copied. Usually nothing needs
    them any more, but the snapshot does if its version was pruned since, so
    the backup is checked afterwards and started over if something is missing.
    """
    ensure_storage()
    dest = Path(args.dest).resolve()
    if dest.exists():
        if not args.force:
            print(f"refusing to write into existing {dest}; pass --force to overwrite", file=sys.stderr)
            return 1
    dest.mkdir(parents=True, exist_ok=True)
    started_at = now_seconds()

    for attempts_left in (2, 1, 0):
        _copy_data(dest)
        missing = _missing_from_backup(dest)
        if not missing:
            break
        if attempts_left:
            print("cleanup removed files during the copy; starting over …")
    else:
        # Every attempt misses them, so they are gone from the server too.
        print(f"WARNING: {len(missing)} file(s) that saved versions need are missing, "
              f"first: {missing[0]}", file=sys.stderr)

    # 3. Secret key (session signing). Without this, all admin sessions
    #    invalidate after a restore and you have to log in fresh; with
    #    it, sessions survive the cutover.
    key_src = DATA_DIR / "secret_key.bin"
    if key_src.exists():
        shutil.copy2(key_src, dest / "secret_key.bin")

    # 4. Metadata for the restore CLI's sanity checks.
    n_obj = sum(1 for _ in (dest / "objects").rglob("*") if _.is_file() and ".tmp." not in _.name)
    n_man = sum(1 for _ in (dest / "manifests").rglob("*.json"))
    meta = {
        "format":             1,
        "source_data_dir":    str(DATA_DIR),
        "created_at":         started_at,
        "object_file_count":  n_obj,
        "manifest_file_count": n_man,
    }
    (dest / "MANIFEST.json").write_text(json.dumps(meta, indent=2))
    print(f"backup complete: {n_obj} objects + {n_man} manifests, "
          f"snapshot at {dest}")
    return 0


def _cli_restore(args) -> int:
    """Replace the current data directory's contents with the contents
    of a backup made by {@code backup}. Refuses to run if the server is
    bound to an active SQLite connection (in practice: just stop the
    server before restoring) and requires --force when DATA_DIR is not
    empty so an accidental overwrite is hard."""
    src = Path(args.source).resolve()
    if not src.is_dir():
        print(f"backup source not found: {src}", file=sys.stderr)
        return 1
    meta_path = src / "MANIFEST.json"
    if not meta_path.exists():
        print(f"not a Shared World backup (no MANIFEST.json in {src})", file=sys.stderr)
        return 1
    try:
        meta = json.loads(meta_path.read_text())
    except json.JSONDecodeError as e:
        print(f"MANIFEST.json is corrupt: {e}", file=sys.stderr)
        return 1
    if meta.get("format") != 1:
        print(f"unsupported backup format: {meta.get('format')}", file=sys.stderr)
        return 1
    if not (src / "shared_world.sqlite").exists():
        print(f"missing shared_world.sqlite in backup", file=sys.stderr)
        return 1

    ensure_storage()
    # Refuse silent overwrite of non-empty data dir.
    existing = []
    for p in (DB_PATH, OBJECTS_DIR, MANIFESTS_DIR, DATA_DIR / "secret_key.bin"):
        if p.exists():
            existing.append(p.name)
    if existing and not args.force:
        print(f"DATA_DIR is not empty (has {', '.join(existing)}); pass --force "
              f"to overwrite", file=sys.stderr)
        return 1

    # Hold-your-hand sanity prompt: ensure no -wal / -shm hanging around
    # from a still-running server. SQLite restore won't open a DB that's
    # got an active writer.
    if (DATA_DIR / "shared_world.sqlite-wal").exists() and not args.force:
        print("shared_world.sqlite-wal present — looks like the server is "
              "still running. Stop it first, or pass --force to proceed "
              "(may corrupt the running DB).", file=sys.stderr)
        return 1

    # Atomic-ish swap: write new SQLite first, then objects/manifests.
    # If we crash midway, the DB is the source of truth — partial
    # objects/manifests will get re-uploaded next session via the
    # missing-objects path; partial DB would brick the server.
    print(f"restoring DB → {DB_PATH}")
    for sidecar in ("shared_world.sqlite-wal", "shared_world.sqlite-shm"):
        (DATA_DIR / sidecar).unlink(missing_ok=True)
    shutil.copy2(src / "shared_world.sqlite", DB_PATH)

    for sub in ("objects", "manifests"):
        target = DATA_DIR / sub
        if target.exists():
            shutil.rmtree(target)
        source = src / sub
        if source.exists():
            print(f"restoring {sub}/ …")
            shutil.copytree(source, target)
        else:
            target.mkdir()

    key_src = src / "secret_key.bin"
    if key_src.exists():
        shutil.copy2(key_src, DATA_DIR / "secret_key.bin")

    print(f"restore complete from snapshot taken at "
          f"{time.strftime('%Y-%m-%d %H:%M:%S', time.localtime(meta.get('created_at', 0)))}.")
    print(f"Next server start will run a row/file drift sweep, so any "
          f"divergence between the DB and the on-disk objects is self-healing.")
    return 0


def _cli_gc_objects(_args) -> int:
    ensure_storage()
    try:
        lock = _lock_data_dir()
    except OSError as e:
        print(f"Could not check whether the server is running: {e}", file=sys.stderr)
        return 1
    if lock is None:
        print("The server is running. Use the Run GC button on its admin page, or "
              "stop the server first.", file=sys.stderr)
        return 1
    with lock:
        init_db()
        conn = sqlite3.connect(DB_PATH, isolation_level=None)
        conn.row_factory = sqlite3.Row
        try:
            result = _gc_objects_and_manifests(conn)
        except ManifestUnreadable as e:
            print(f"Nothing was deleted: {e}", file=sys.stderr)
            return 1
        finally:
            conn.close()
    print(f"Removed {result['removed_objects']} object(s) "
          f"({result['freed_object_bytes']/1024/1024:.2f} MiB)")
    print(f"Removed {result['removed_manifests']} manifest(s) "
          f"({result['freed_manifest_bytes']/1024:.1f} KiB)")
    return 0


def _cli_rotate_token(args) -> int:
    ensure_storage()
    init_db()
    token = secrets.token_urlsafe(32)
    with sqlite3.connect(DB_PATH) as conn:
        cur = conn.execute(
            "UPDATE users SET auth_secret_hash = ? WHERE user_id = ?",
            (hash_secret(token), args.user_id),
        )
    if cur.rowcount != 1:
        print(f"no such user: {args.user_id}", file=sys.stderr)
        return 1
    print(f"Rotated token for '{args.user_id}'. Old token no longer works.")
    print("New token — save this, it will not be shown again:")
    print(f"  {token}")
    return 0


def cli_main() -> int:
    parser = argparse.ArgumentParser(prog="sync_server", description="Shared World admin CLI")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_serve = sub.add_parser("serve", help="Run the production server.")
    p_serve.add_argument("--host", default="127.0.0.1",
                         help="Address to listen on (default: this machine only).")
    p_serve.add_argument("--port", default=5000, type=int)
    p_serve.set_defaults(func=_cli_serve)

    p_tune = sub.add_parser("tune",
                            help="Show which speed settings suit this machine, and why.")
    p_tune.set_defaults(func=_cli_tune)

    p_create = sub.add_parser("create-user", help="Register a new user and print their token.")
    p_create.add_argument("user_id")
    p_create.add_argument("--display-name", default=None,
                          help="Human-readable name (default: same as user_id)")
    p_create.set_defaults(func=_cli_create_user)

    p_list = sub.add_parser("list-users", help="List registered users.")
    p_list.set_defaults(func=_cli_list_users)

    p_delete = sub.add_parser("delete-user", help="Remove a user; their token stops working.")
    p_delete.add_argument("user_id")
    p_delete.set_defaults(func=_cli_delete_user)

    p_rotate = sub.add_parser("rotate-token", help="Issue a new token for a user, invalidating the old.")
    p_rotate.add_argument("user_id")
    p_rotate.set_defaults(func=_cli_rotate_token)

    p_grant = sub.add_parser("grant-admin", help="Mark a user as a dashboard admin.")
    p_grant.add_argument("user_id")
    p_grant.set_defaults(func=_cli_grant_admin)

    p_revoke = sub.add_parser("revoke-admin", help="Remove a user's admin privileges.")
    p_revoke.add_argument("user_id")
    p_revoke.set_defaults(func=_cli_revoke_admin)

    p_gc = sub.add_parser("gc-objects",
                          help="Reclaim disk for unreferenced objects + manifests. "
                               "Only while the server is stopped.")
    p_gc.set_defaults(func=_cli_gc_objects)

    p_bk = sub.add_parser("backup",
                          help="Snapshot DATA_DIR (sqlite + objects + manifests) to dest.")
    p_bk.add_argument("dest",
                      help="Directory to write the backup into (created if missing).")
    p_bk.add_argument("--force", action="store_true",
                      help="Overwrite an existing backup at dest.")
    p_bk.set_defaults(func=_cli_backup)

    p_rs = sub.add_parser("restore",
                          help="Replace DATA_DIR contents with a backup directory.")
    p_rs.add_argument("source",
                      help="Path to a backup directory previously written by `backup`.")
    p_rs.add_argument("--force", action="store_true",
                      help="Proceed even if DATA_DIR is not empty or the WAL file "
                           "looks like a running server.")
    p_rs.set_defaults(func=_cli_restore)

    args = parser.parse_args()
    return args.func(args)


_CLI_COMMANDS = {"serve", "tune", "create-user", "list-users", "delete-user", "rotate-token",
                 "grant-admin", "revoke-admin", "gc-objects",
                 "backup", "restore"}

if __name__ == "__main__":
    if len(sys.argv) > 1 and sys.argv[1] in _CLI_COMMANDS:
        sys.exit(cli_main())
    main()
