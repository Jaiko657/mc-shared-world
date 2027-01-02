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
