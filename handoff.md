# Shared World — Developer Handoff

> One-document orientation for anyone picking up this project. Read top-to-bottom
> once; after that, the **"Where to look in the code"** section is the daily
> reference. The full original design intent lives in
> [Shared_World_Design_Specification.pdf](Shared_World_Design_Specification.pdf);
> this document is shorter, reflects what actually shipped, and supersedes the spec
> wherever they disagree.

---

## 1. TL;DR

A Minecraft mod (Fabric, Forge and NeoForge) plus a Python/Flask sync server that turns a normal
single-player Minecraft world into a "shared" world managed by a small
authoritative service. **Exactly one player holds the lease at a time**;
on Save & Quit the lease holder uploads the new version and the server
commits it. Mid-play **autosave checkpoints** every few minutes shrink
the network/power-loss loss window from "the whole session" to "a few
minutes." Content-addressed dedup means commits ship only what changed.
Per-user **ACLs** gate every world; the server's admin **dashboard** is
the operations console. Live in production on a Pi Zero W behind Caddy
+ Let's Encrypt + DuckDNS.

The MVP works end-to-end. Two-and-up clients can share, take turns
playing, auto-checkpoint, recover from disconnects, and the admin can
promote a stale autosave to a real commit when the lease-holder vanishes.

---

## 2. Quick start

### Local development server (Python 3.10+)

```powershell
cd server
python -m venv .venv
.\.venv\Scripts\Activate.ps1            # Windows; or `source .venv/bin/activate` on Unix
pip install -r requirements.txt

# Optional but realistic — register users so the server enforces ACLs:
python sync_server.py create-user matt --display-name "Matt"
python sync_server.py grant-admin matt
python sync_server.py create-user clienta --display-name "Client A"

python sync_server.py                   # Flask dev server on http://127.0.0.1:5000
```

Dashboard at `http://127.0.0.1:5000/admin/login`. Sign in with `matt`'s
user_id + token.

### Production server on a Pi

See [docs/deploy.md](docs/deploy.md). One-line summary: systemd unit for
the Flask app + Caddy reverse proxy fetching Let's Encrypt certs via
TLS-ALPN-01 + DuckDNS cron for dynamic DNS + daily backup cron. Designed
to run on a Pi Zero W (ARMv6, 512 MB RAM) although **Pi Zero 2W or
better is strongly recommended** for any non-trivial use.

### Mod (JDK 21)

```powershell
cd mod
.\gradlew.bat :shared-world:1.21.1-neoforge:runClient    # ClientA
.\gradlew.bat :shared-world:1.21.1-neoforge:runClient2   # ClientB
```

Each `runClient*` task launches that Minecraft and loader with this mod,
with **stable offline player UUIDs** (`ClientA` / `ClientB`), so the two
clients behave like two distinct Minecraft players. Each has its own
game directory, so `auth_token` etc. differ per client.

### First-run smoke test

1. **ClientA**: open Singleplayer list. Select a local world. Click **Edit**
   → green-dot **Share to Sync Server** at the bottom. Stay on the screen
   until the success toast.
2. **ClientA**: world now has a green badge in the list. Click Play.
3. **ClientA**: place blocks. Wait through one auto-checkpoint cycle
   (watch the bottom-right "Uploading checkpoint…" overlay flash, plus
   the dashboard's **Autosave** row update). Save & Quit.
4. **Dashboard**: refresh `/admin`. World appears in the "Right now"
   widget while leased, in the table afterward, with v1 published.
5. **ClientB**: world list shows nothing (no ACL). Have an admin grant
   `clientb` player access from the world detail page.
6. **ClientB**: world list bottom-row has a `↓` icon next to Create New
   World. Click. Browser screen shows the world with a green bar.
   "Get a copy" → world downloads → bounce to a refreshed list → Play.
7. **ClientB**: play, Save & Quit. Watch v2 land on the dashboard.

---

## 3. Repository layout

```
SharedWorld/
├─ README.md                              user-facing docs
├─ handoff.md                             this file
├─ Shared_World_Design_Specification.pdf  original design intent (out of date in places)
├─ docs/
│  └─ deploy.md                           Pi production deployment runbook
│
├─ mod/                                   Gradle multi-module mod
│  ├─ shared-world-core/                  pure Java, no Minecraft deps, unit-tested
│  │  └─ src/main/java/com/sharedworld/core/
│  │     ├─ Hashing.java                  sha256 helpers
│  │     ├─ Lease.java                    bare lease record (token + expiry)
│  │     ├─ LeaseGrant.java               lease + agreed contract + recovery flag + base_manifest_hash
│  │     ├─ LocalCacheMetadata.java       sharedworld.json marker reader/writer
│  │     ├─ Manifest.java                 canonical-JSON manifest with deterministic hash
│  │     ├─ ManifestBuilder.java          walks a world dir into a Manifest
│  │     ├─ ManifestPaths.java            path validation (anti-traversal, anti-backslash)
│  │     ├─ ObjectRef.java                {hash, size} per file entry
│  │     ├─ SyncClient.java               HTTP/2 client for /api/*
│  │     ├─ SyncException.java            transport/protocol errors
│  │     ├─ RecoveryPendingException.java thrown on 423 Locked
│  │     ├─ WorldSync.java                upload-from-dir + download-to-dir orchestration
│  │     ├─ ExcludeRules.java             include/exclude policy for the world walker
│  │     └─ protocol/Protocol.java        wire DTOs (records)
│  │
│  └─ shared-world/                       the mod, for every version and loader (depends on core)
│     └─ src/main/java/com/sharedworld/mod/
│        ├─ platform/                     loader entry classes, and calls that differ by version
│        ├─ mixin/                        access to private parts of vanilla screens
│        ├─ SharedWorldMod.java           startup, health probe, toasts, error wording
│        ├─ Config.java                   settings and their file (server_url, auth_token, intervals, debug toggle)
│        ├─ Identity.java                 single source of truth for "who am I?"
│        ├─ LeaseManager.java             heartbeat thread + degraded callback + grace timer
│        ├─ CheckpointScheduler.java      ticked auto-checkpoint loop while playing
│        ├─ SharedWorldEvents.java        ServerAboutToStart / ServerStopped hooks (commit pipeline)
│        ├─ ShareWorkflow.java            closed-world initial share pipeline (progress callback)
│        ├─ SharedWorldCommands.java      /sharedworld claim|status|... commands
│        ├─ WorldStripper.java            level.dat/Data/Player promotion + strip + locked-file skip
│        ├─ ModSet.java                   loaded-mod IDs + canonical sha256, for drift detection
│        ├─ ExternalMetadata.java         side index at <gameDir>/sharedworld/worlds/<id>/meta.json
│        └─ client/                       client-only screens & cache
│           ├─ SharedWorldClientEvents.java   SelectWorldScreen + EditWorldScreen wiring, badges, tooltips
│           ├─ PreLaunchScreen.java           probe → mod-set check → download → acquire → play
│           ├─ ShareProgressScreen.java       closed-world share progress + manual Continue button
│           ├─ ModSetWarningScreen.java       mod-set drift warning shown by PreLaunchScreen
│           ├─ SharedWorldsBrowserScreen.java polished server-world catalogue (state bars, search, auto-refresh)
│           ├─ GenerateInviteScreen.java      owner-side 5-digit invite code modal
│           ├─ RedeemInviteScreen.java        recipient-side invite redemption modal
│           ├─ RecoveryScreen.java            3-button recovery modal
│           ├─ LeaseLostScreen.java           force-disconnect modal after 30s of lease loss
│           ├─ WorldStateCache.java           per-world status cache + auto-update
│           ├─ LocalUpdater.java              download via manifest+objects, apply to local dir
│           ├─ LocalCacheCleaner.java         pre-extract cleanup
│           ├─ DebugOverlay.java              optional top-left HUD (UUID, lease, activity)
│           ├─ CheckpointOverlay.java         bottom-right "Uploading checkpoint…" pulsing label
│           ├─ LeaseStatusOverlay.java        top-of-screen red pill + grace-window tick handler
│           ├─ SaveQuitOverlay.java           live upload status overlaid on vanilla "Saving world…"
│           └─ OverlayActivity.java           process-wide pointer to current background sync activity
│
└─ server/                                Flask + SQLite sync service
   ├─ requirements.txt                    Flask + waitress only
   ├─ requirements-dev.txt                + pytest
   ├─ sync_server.py                      monolithic Flask app + CLI + dashboard
   ├─ templates/                          Jinja2 admin templates
   │  ├─ base.html                        layout with nav + flash messages
   │  ├─ login.html
   │  ├─ dashboard.html                   headline strip + "Right now" widget + cards + worlds table
   │  ├─ world_detail.html                ACL panel + autosave card + promote button + sessions timeline
   │  ├─ users.html                       user CRUD with rotate-token
   │  ├─ token_shown.html                 one-shot token display
   │  ├─ events.html                      audit log viewer
   │  └─ config.html                      read-only runtime config
   ├─ static/style.css                    dark theme, no JS framework
   ├─ tests/                              pytest suite — 59 tests
   │  ├─ conftest.py                      per-test temp data dir + fresh server module reload
   │  ├─ test_objects.py                  content-addressed PUT/GET, idempotency, missing-list
   │  ├─ test_manifests.py                manifest validation, canonical-JSON parse round-trip
   │  ├─ test_commit.py                   commit invariants (lease, base_version, manifest-stored)
   │  ├─ test_checkpoint.py               checkpoint pointer semantics + promote
   │  ├─ test_gc.py                       orphan sweep, dedup ratio, manifest_objects population
   │  ├─ test_acl.py                      role gating, list filter, grant/revoke
   │  ├─ test_invites.py                  5-digit code + redeem + rate-limit + one-active-per-world
   │  └─ test_backup_restore.py           CLI round-trip
   └─ dev-data/                           created on first run
      ├─ shared_world.sqlite              + WAL/SHM files
      ├─ secret_key.bin                   Flask session signing (auto-generated)
      ├─ objects/<aa>/<full-sha256>       content-addressed blobs
      ├─ manifests/<aa>/<full-sha256>.json canonical-JSON manifests
      └─ logs/
```

---

## 4. Core concept — the single-writer lease

The whole system protects one invariant:

> **At most one valid lease per world, ever.**

Everything else hangs off this:

- A client may only play a managed shared world while it holds a valid lease.
- A commit (publishing a new version) only succeeds if the same token is
  still valid at commit time, not just at acquire time.
- The lease is released **as the atomic outcome** of a successful
  commit — never before.
- A partial or failed upload never becomes the current version.
- The server is authoritative; local saves are caches. On conflict, server wins.

If you preserve those, the system stays correct. Break any of them —
even with good intentions — and you risk corrupting shared state.

---

## 5. Server state machine

The server tracks a small state per world. **Lazy transitions** (in
`_lazy_transition()` in `sync_server.py`) move worlds between states as
side effects of incoming requests; there is no background sweeper.

```
                       acquire (with ACL role)
        ┌──────────────────────────────────────────────┐
        ▼                                              │
   ┌───────────┐                                       │
   │ AVAILABLE │ ────────────────────▶ commit_world ───┘
   └───────────┘                       (atomic: bump version,
        ▲                               clear lease, drop checkpoint pointer)
        │                                              │
        │  release / commit                            │
        │                                              │
        │                ┌───────────┐                 │
        └──────────────  │  LEASED   │  ◀──────────────┘
                         └─────┬─────┘
                               │ heartbeat fails / lease_expires_at < now
                               ▼
                         ┌───────────┐
                         │   DIRTY   │  ◀── recovery_owner_* = original holder
                         └─────┬─────┘  ◀── checkpoint_manifest_hash preserved if set
                               │      ◀── foreign accounts get 423 Locked
                               │
       ┌───────────────────────┼─────────────────────────┐
       ▼                       ▼                         ▼
  recovery owner          admin clears recovery     admin promotes
  re-acquires             (abandons local AND       checkpoint to
  (recovery=true)         autosave; revert to       a real commit
                           last commit)              (version bump)
       │                       │                         │
       └───────────────────────┴─────────────────────────┘
                               ▼
                          AVAILABLE
```

Notes worth remembering:

- **DIRTY** exists because a network drop during play used to silently
  strand the player's local changes. Now the world is locked to that
  player until they resolve via the **Recovery** modal, OR the admin
  intervenes via the dashboard.
- **The lease contract** (heartbeat interval, lease seconds) is declared
  by the client at acquire time. Server clamps to a sane band
  (10 ≤ hb ≤ 600, hb ≤ lease ≤ 10×hb) and uses those values for renewals.
- **Checkpoints do NOT bump current_version.** They write to a pointer
  on the `worlds` row (`checkpoint_manifest_hash`, `checkpoint_at`,
  `checkpoint_by`) that survives the LEASED→DIRTY transition. Only
  real commits or admin promote-checkpoint move `current_version`.

---

## 6. Identity & ACL model

Two independent identities; do not conflate them.

| Layer | Identity | Source | Used for |
|---|---|---|---|
| **Minecraft player** | offline UUID derived from `--username` launch arg | Gradle `runClient` config (`ClientA`/`ClientB`) | `playerdata/<uuid>.dat`, inventory, position |
| **Sync server user** | `user_id` string (e.g. `clienta`) | bearer token in mod `auth_token` config, resolved by server | lease owner, audit actor, recovery owner, dashboard login, ACL |

The mod's [`Identity`](mod/shared-world/src/main/java/com/sharedworld/mod/Identity.java)
class is the single source of truth for the second layer, populated at
startup by the `/api/health` probe.

### Authentication

| Condition | Behaviour |
|---|---|
| `users` table is empty | Dev mode: every API request anonymous; body-supplied `account` trusted; startup logs a warning. |
| `users` table has rows | Bearer required (`Authorization: Bearer <token>`); resolved to a `user_id` via sha256 hash; body's `account` ignored. |

Switching modes is automatic — the first `create-user` flips the server
into bearer mode on the next request.

### Authorization (ACLs)

Each world has a `world_acl(world_id, user_id, role)` table. Roles:

- **`owner`** — granted automatically to the user who created the world.
  Cannot be revoked from the dashboard (would orphan the world).
- **`player`** — granted by admins from the world detail page's Access section.

A `player` only gets a lease if their game has the mods and the Minecraft
version the world needs, because Minecraft would otherwise delete or upgrade
parts of it for everyone. Owners and admins can play with anything, and that is
how the needs change. See "Keeping worlds intact" in `sync_server.py`.

Mods up to 1.2.0 can't say what they have, so they skip this check until the
owner updates the world. See "API versions" in the same file.

Gated endpoints:

| Endpoint | ACL check |
|---|---|
| `GET /api/worlds` (list) | Filtered to worlds the caller has a role on; admins see everything |
| `GET /api/worlds/<id>/status` | Caller must have a role (or be admin) |
| `GET /api/worlds/<id>/manifest` | Same |
| `POST /api/worlds/<id>/lease/acquire` | Same |
| `POST /commit`, `/checkpoint`, `/lease/renew`, `/lease/release`, `/recovery/discard` | Implicitly gated — they require a lease token, which can only be obtained via acquire |
| `PUT /api/objects/<hash>`, `GET /api/objects/<hash>`, `POST /api/manifests`, `POST /api/manifests/_changes`, `GET /api/manifests/<hash>` | Auth-only, not world-scoped (objects are content-addressed; sharing across worlds is the point) |

Admins (`users.is_admin = 1`) bypass all ACL checks.

---

## 7. Wire protocol (HTTP + JSON, content-addressed)

All paths under `/api/*`. Lease-scoped endpoints carry `X-Lease-Token`.
TLS terminated by Caddy in production; mod prefers HTTP/2 via ALPN.

```
GET    /api/health                                  (unauth)

POST   /api/worlds                                  body: {display_name, dirty_max_seconds?}
GET    /api/worlds                                  filtered by ACL
GET    /api/worlds/<id>/status                      full row
GET    /api/worlds/<id>/manifest                    {manifest_hash} of current version
GET    /api/worlds/<id>/versions                    history list

POST   /api/worlds/<id>/lease/acquire               body: {account?, display_name?, base_version,
                                                            heartbeat_interval_seconds?, lease_seconds?,
                                                            game?, resumes?}
                                                    → returns lease + base_manifest_hash
                                                    → 423 + RecoveryPendingResponse on DIRTY foreign-account
                                                    → 412 if the player's game would damage the world
POST   /api/worlds/<id>/lease/renew                 X-Lease-Token
POST   /api/worlds/<id>/lease/release               X-Lease-Token
POST   /api/worlds/<id>/recovery/discard            same-account-only

POST   /api/objects/missing                         body: {hashes: [...]}  → {missing: [...]}
PUT    /api/objects/<hash>                          streaming body; server hashes-as-it-receives
GET    /api/objects/<hash>                          raw bytes
POST   /api/manifests                               body: canonical manifest JSON → {hash, ...}
GET    /api/manifests/<hash>                        canonical JSON

POST   /api/worlds/<id>/checkpoint                  X-Lease-Token, base_version, manifest_hash
                                                    → updates checkpoint pointer, extends lease,
                                                       does NOT bump current_version
POST   /api/worlds/<id>/commit                      X-Lease-Token, base_version, manifest_hash
                                                    → atomically bumps version, clears lease,
                                                       clears checkpoint pointer

# admin / read-only
GET    /api/admin/storage                           {objects_count, live_bytes, dedup_ratio, ...}
GET    /api/admin/audit-events                      recent events
```

Wire DTOs live in
[`Protocol.java`](mod/shared-world-core/src/main/java/com/sharedworld/core/protocol/Protocol.java)
as Java records using snake_case fields. Every 4xx/5xx for `/api/*`
returns `{error, message}` JSON (Flask's default HTML error pages are
overridden by a global error handler so the mod never sees `<!doctype html>...`).

---

## 8. Manifest + content-addressed object store

A world version is described by a **manifest**: canonical JSON listing
every included file as `{path, hash, size}`. The manifest's own identity
is `sha256(canonicalJsonBytes())`. The server stores:

- **Objects**: deduplicated by sha256 of the file bytes. One copy on disk
  per unique content blob, referenced by zero or more manifests.
- **Manifests**: the JSON document itself, on disk, referenced by zero or
  more `world_versions` rows.

Indexed in SQLite:

```sql
-- (key columns only)
worlds(world_id, display_name, current_version, current_manifest_hash, state, ...,
       checkpoint_manifest_hash, checkpoint_at, checkpoint_by)
world_versions(world_id, version, manifest_hash, created_by, created_at, total_size_bytes, ...)
manifests(hash, size_bytes, entry_count, created_at)
manifest_objects(manifest_hash, object_hash)         -- per-version object membership index
storage_objects(sha256, size_bytes, ref_count, path, created_at)
world_acl(world_id, user_id, role, granted_at, granted_by)
users(user_id, display_name, auth_secret_hash, is_admin, last_used_at, created_at)
audit_events(event_id, world_id, actor_user_id, event_type, detail_json, created_at)
```

### Upload flow

1. Mod walks world dir → builds in-memory `Manifest`.
2. `POST /api/objects/missing` with the manifest's distinct hashes.
3. Server replies with the subset it doesn't have (cross-checks DB row AND on-disk file presence).
4. Mod `PUT /api/objects/<hash>` for each missing one. Server streams the body, hashes incrementally, atomic-renames into `objects/<aa>/<hash>` on match (or 409s on mismatch).
5. Mod `POST /api/manifests` with the canonical JSON. Server verifies every referenced object exists, then stores the JSON.
6. Mod `POST /commit` (or `/checkpoint`). Server validates lease + base_version, inserts world_versions row, atomically clears the lease (for commit) or updates the pointer (for checkpoint).
7. Retention prunes old world_versions rows. Auto-GC sweeps any objects/manifests no longer referenced.

### Download flow

1. Mod fetches the target manifest by hash.
2. Hashes local files; anything matching by `{path, hash, size}` stays put.
3. Fetches only the missing objects via `GET /api/objects/<hash>`.
4. Deletes local files not in the manifest (except `sharedworld.json` and `session.lock`, which are always preserved).

### Drift self-healing

On startup the server:
- Sweeps `*.tmp.*` files in `objects/` and `manifests/` (incomplete writes from a crash).
- Purges `storage_objects` rows whose files have gone missing (someone manually wiped `objects/`, partial restore from backup, etc.) — next upload re-stores the bytes; without this, uploads silently no-op and downloads 404.
- Runs object/manifest GC.

---

## 9. Auto-checkpoints (mid-play autosave)

While playing a shared world, the mod's `CheckpointScheduler` watches
the integrated-server tick. Every `checkpoint_interval_seconds` (default
300; 0 disables):

1. **On server thread**: `MinecraftServer.saveEverything(...)` flushes
   the world to disk so the staged copy is consistent.
2. **On a daemon thread**: stage a stripped copy, build a manifest, upload
   any new objects, `POST /api/manifests`, `POST /api/worlds/<id>/checkpoint`.
3. Server stores the manifest hash as a **pointer on the worlds row**.
   No `world_versions` row is inserted; `current_version` is unchanged.
4. Lease is extended by `agreed_lease_seconds` — a successful checkpoint
   doubles as a strong heartbeat.

Why a pointer, not a version row: users complained that an hour of play
producing `v1..v12` flooded the version history. Now `v1` is the
beginning of the session, `v2` is the Save & Quit. In between, the
"autosave" line on the dashboard ticks every interval but doesn't
clutter the version timeline.

### Resolution paths when a session dies without a clean commit

If the lease holder crashes / loses network / closes the game without
Save & Quit, the lease expires and the world enters DIRTY. The
checkpoint pointer survives. From there:

- **Same account re-acquires** → recovery flow in the mod (Resume /
  Save Private Copy / Discard).
- **Admin clicks "Promote autosave to v(N+1)"** on the world detail page
  → the checkpoint manifest becomes a real version; world goes AVAILABLE;
  pointer cleared. Anything the holder did after the autosave is lost
  (with explicit admin consent).
- **Admin clicks "Clear recovery (abandon autosave)"** → reverts to the
  last real commit; both the holder's local changes AND the autosave
  are discarded.

---

## 10. Mod UI — where things live

| Surface | What it does |
|---|---|
| **SelectWorldScreen badge** (left of each shared-world row) | Color-coded state — green available, blue local copy, yellow leased, red dirty. Hover: multi-line tooltip with full status (holder, lease countdown, recovery owner, etc.). |
| **SelectWorldScreen icon button** (top-right, `↓`) | Opens the Shared Worlds browser. Tooltip: "Download Shared World". |
| **EditWorldScreen button** ("Share to Sync Server") | Anchored below vanilla's Reset/Open/Backup column. Greyed out / re-labelled "Already shared" when applicable. Status dot prefix: green when `/api/health` ok, red on failure. |
| **SharedWorldsBrowserScreen** | Polished server-world catalogue. Status strip with pulsing live dot + filter box; per-row state bar, version pill, world id, state-coloured subtitle (live download progress when in flight); auto-refreshes every 10s; "Get a copy" / "Already local" / "Downloading…" right-side button; **"Invite"** per row when `can_invite`; **"Redeem code"** top-right corner. |
| **ShareProgressScreen** | Full-screen progress modal for "Share to Sync Server". Status line ticks `Registering → Preparing → Uploading 7/13 · 12.3 MiB / 24.1 MiB → manifest → commit → Done.` Manual **Continue to world list** button (avoids vanilla level-summary race on auto-navigate). |
| **GenerateInviteScreen** / **RedeemInviteScreen** | Owner mints a 5-digit code with 5-min countdown (Copy button); recipient pastes it in the redeem screen, world appears in their browser list with green badge. |
| **PreLaunchScreen** | Probe → optional download → mod-set check → acquire-lease → joinWorld. On 409 contention shows a friendly sentence ("ClientA is playing this world right now · try again in 87s"). On mod-set drift swaps in the ModSetWarningScreen. |
| **ModSetWarningScreen** | Two-column "Missing here / Extra here" diff between the world's recorded mod set and the loaded one (resolves IDs to display names). Play anyway / Cancel. |
| **RecoveryScreen** | 3-option modal for DIRTY worlds (Resume / Save private copy / Discard). |
| **LeaseLostScreen** | Force-disconnect modal that fires 30s after heartbeat failure. Two terminal actions: "Quit — recover on next launch" / "Quit — discard local changes". |
| **CheckpointOverlay** (bottom-right HUD) | Always-on; pulses "Uploading checkpoint…" while `CheckpointScheduler.BUSY` is set. |
| **LeaseStatusOverlay** (top-center HUD) | Red pill "Lease lost — Save & Quit will NOT upload" while `LeaseManager.isDegraded()`. Drives the LeaseLostScreen grace timer. |
| **SaveQuitOverlay** (composite on vanilla's loading screen) | Renders live upload status on top of vanilla's "Saving world…" during Save & Quit. Reads `OverlayActivity.message()` per frame from `ScreenEvent.Render.Post`, since the client main thread is blocked during the upload and can't accept a `setScreen` swap. |
| **DebugOverlay** (top-left HUD) | Optional; gated by `show_debug_overlay` config. Three blocks: identity (UUID), lease (color-coded "held v37 · renews 23s" / red "lost"), and current activity ("checkpoint: Uploading object 7/13"). |

---

## 11. Configuration

### Server env vars

| Var | Default | Effect |
|---|---|---|
| `SHARED_WORLD_DATA` | `./dev-data` | Root for SQLite, objects/, manifests/, secret_key |
| `SHARED_WORLD_MAX_OBJECT_BYTES` | 64 MiB | Hard limit per single object PUT |
| `SHARED_WORLD_UPLOAD_CHUNK` | 64 KiB | Streaming buffer per read in PUT /objects |
| `SHARED_WORLD_RETAIN_VERSIONS` | 50 | Keep last N `world_versions` rows per world; 0 disables |
| `SHARED_WORLD_AUTO_GC` | 1 | Run object/manifest GC after every commit/rollback/world-delete/startup |
| `SHARED_WORLD_GC_SAFETY_SECONDS` | 120 | GC leaves unreferenced objects newer than this alone (protects in-flight uploads) |
| `SHARED_WORLD_SECRET_KEY` | auto-generated, persisted | Flask session signing key |

### Mod config (`config/sharedworld-common.toml` per game directory)

| Key | Default | Notes |
|---|---|---|
| `server_url` | `http://127.0.0.1:5000` | Use `127.0.0.1` not `localhost` (IPv6 fallback issues on Windows) |
| `auth_token` | `""` | The user's bearer token |
| `heartbeat_interval_seconds` | 45 | Sent in lease-acquire body; server clamps |
| `lease_seconds` | 180 | Sent in lease-acquire body; server clamps |
| `checkpoint_interval_seconds` | 300 | Mid-play autosave cadence; 0 = off; range 0–3600 |
| `state_poll_interval_seconds` | 2 | World-list badge refresh cadence |
| `show_debug_overlay` | false | Top-left HUD (identity + lease + activity) |

(`account_id` was removed — identity comes from the bearer.)

---

## 12. Where to look in the code

When you need to change…

| Concern | Start here |
|---|---|
| Add a new wire endpoint | [`Protocol.java`](mod/shared-world-core/src/main/java/com/sharedworld/core/protocol/Protocol.java) for the DTO, then [`SyncClient.java`](mod/shared-world-core/src/main/java/com/sharedworld/core/SyncClient.java), then the route in [`sync_server.py`](server/sync_server.py) |
| Change the lease state machine | `_lazy_transition()` in `sync_server.py` + `lease_acquire` |
| Change what gets uploaded (exclude rules) | [`ExcludeRules.java`](mod/shared-world-core/src/main/java/com/sharedworld/core/ExcludeRules.java) (also referenced by `WorldStripper.copyTree` to skip locked files like `session.lock`) |
| Change what gets stripped from `level.dat` | [`WorldStripper.java`](mod/shared-world/src/main/java/com/sharedworld/mod/WorldStripper.java) |
| Add a button to the world list / edit screen | [`SharedWorldClientEvents.onScreenInit`](mod/shared-world/src/main/java/com/sharedworld/mod/client/SharedWorldClientEvents.java) |
| Change pre-launch ordering | [`PreLaunchScreen.run()`](mod/shared-world/src/main/java/com/sharedworld/mod/client/PreLaunchScreen.java) |
| Change recovery options | [`RecoveryScreen.java`](mod/shared-world/src/main/java/com/sharedworld/mod/client/RecoveryScreen.java) |
| Change heartbeat / checkpoint timing | [`LeaseManager.java`](mod/shared-world/src/main/java/com/sharedworld/mod/LeaseManager.java) + [`CheckpointScheduler.java`](mod/shared-world/src/main/java/com/sharedworld/mod/CheckpointScheduler.java) |
| Change identity resolution | [`Identity.java`](mod/shared-world/src/main/java/com/sharedworld/mod/Identity.java) + `/api/health` response in `sync_server.py` |
| Add a config field | [`Config.java`](mod/shared-world/src/main/java/com/sharedworld/mod/Config.java) + add a translation in [`en_us.json`](mod/shared-world/src/main/resources/assets/sharedworld/lang/en_us.json) |
| Add a dashboard page | new route in `sync_server.py` with `@admin_required`, new template under `server/templates/` extending `base.html` |
| Add a CLI subcommand | `cli_main()` in `sync_server.py` |
| Change retention behaviour | `_prune_old_versions()` in `sync_server.py` |
| Change auto-GC trigger | `_gc_objects_and_manifests()` + sites that call it after `commit_world` / `admin_rollback` / `admin_delete_world` |

---

## 13. Build, run, test

### Mod

```powershell
cd mod
.\gradlew.bat :shared-world:buildAll                    # every mod jar, into build/jars/
.\gradlew.bat :shared-world-core:test                # pure-Java unit tests (45)
.\gradlew.bat :shared-world:1.21.1-neoforge:compileJava # quick compile-check
.\gradlew.bat :shared-world:1.21.1-neoforge:runClient   # ClientA dev launch
.\gradlew.bat :shared-world:1.21.1-neoforge:runClient2  # ClientB dev launch (separate gameDir)
```

JDK 21 is required; Gradle downloads JDK 17 for the 1.20.1 targets and JDK 25
for 26.4.1. The first
build pulls several GB of Minecraft and mod loader files. See
[docs/minecraft-versions.md](docs/minecraft-versions.md) for how one source tree
serves every version.

### Server

```powershell
cd server
python sync_server.py                                # dev server (Flask + debug)
python sync_server.py list-users
python sync_server.py create-user alice              # prints token once
python sync_server.py grant-admin alice
python sync_server.py rotate-token alice             # invalidates the old token
python sync_server.py delete-user alice
python sync_server.py gc-objects                     # manual GC pass
python sync_server.py backup /path/to/dest           # consistent snapshot
python sync_server.py restore /path/to/snap [--force]
```

Tests (50 of them):

```powershell
pip install -r requirements-dev.txt
python -m pytest tests/ -q
```

### Production deployment

[docs/deploy.md](docs/deploy.md) walks through the Pi setup. Current live
deployment uses:

- Pi Zero W (ARMv6 single-core 1 GHz, 512 MB RAM) — works, slow
- Raspbian 13 Trixie
- Waitress (one thread, single-writer invariant)
- Caddy 2.11.3 (ARMv6 binary swapped over the apt build which is ARMv7-only)
- DuckDNS via cron (`*/5 *` poke of the update URL)
- TLS via Let's Encrypt over TLS-ALPN-01 (port 80 unforwarded; cert renews via port 443)
- Daily 03:00 backup cron with 14-day retention

---

## 14. Known limitations / deliberate gaps

These are **on purpose**, not bugs. Don't accidentally close them:

1. **One mod-set across all clients.** If ClientA installs JEI and
   ClientB doesn't, downloading the shared world will produce subtle
   breakage (missing items, mod-injected blocks turning into vanilla).
   Mod compat is the user's responsibility — we don't detect or warn.
2. **No region-aware deltas.** A single block change invalidates a whole
   `r.x.z.mca` region file (~1–5 MiB). Spec V4 covered this; we never
   implemented it. Practical impact: incremental commits ship more bytes
   than they could.
3. **Save & Quit is the only "clean" commit trigger.** Checkpoints are
   recovery anchors only — they don't increment the public version
   counter. Mid-play network drop loses everything since the last
   autosave (≤ `checkpoint_interval_seconds`).
4. **No per-user dashboard.** The admin dashboard requires `is_admin=1`.
   Non-admin users have no UI for managing their own worlds — they get
   an empty filtered list via the API. Deliberate; users shouldn't have
   access to operational data.
5. **Token is the dashboard password.** No separate password scheme.
   One credential per user. Intentional simplicity.
6. **Dashboard auto-refresh on a forgotten tab keeps the Pi warm.** 15-second
   meta-refresh on `/admin`. Idle tabs add load. Close them.
7. **One server process per data folder.** Threads are fine: every state
   change re-checks itself inside a database transaction. A second process
   isn't, because the object cache and `_STORE_LOCK` live in memory.
8. **No external metadata directory.** Spec §1.5 wanted a
   `.minecraft/sharedworld/worlds/<world_id>/` mirror so a renamed save
   folder could be reconnected. We only have the in-folder marker —
   renaming a save folder breaks the link to the server. Footgun.
9. **CSRF tokens are per-session, not per-form.** Sufficient for the
   admin threat model.
10. **Audit events are never deleted.** They outlive world deletion.
    Will grow unboundedly. At some point pagination will hit DB perf;
    not yet.
11. **Pi Zero W is slow.** Single-core ARMv6 with no SHA-256 hardware
    extensions. First-share of a 16 MiB world takes 20–30 s; incremental
    commits 3–8 s. Pi Zero 2W (ARMv8) would be ~5–10× faster everywhere.

---

## 15. Things to *not* regress

If you change one of these, you've broken an invariant:

1. **The lease must be cleared in the same DB transaction that bumps
   `current_version`** (`commit_world` in `sync_server.py`).
2. **`base_version` must be re-checked at commit time**, not just at
   acquire time. (Same for checkpoint.)
3. **The lock token must be re-checked at commit time**, not just at
   acquire time.
4. **The mod must acquire the lease before calling `joinWorld()`.**
   `PreLaunchScreen` enforces this; `ServerAboutToStartEvent` confirms it.
5. **A failed upload must never become the current version.** Objects
   are content-addressed and may land in storage, but a `world_versions`
   row is only inserted inside the commit transaction. Orphans are
   harmless and the GC sweeps them.
6. **`Data/Player` must be promoted to `playerdata/<host-uuid>.dat`
   before being stripped** from the upload. Strip without promote =
   lost host state.
7. **Identity for mutating requests must come from the bearer, not
   from the request body**, in auth mode. `_actor_identity()`
   enforces this.
8. **ACL on `lease_acquire` is the choke point.** Don't add an
   unauthenticated way to obtain a lease.
9. **CSRF tokens on every admin POST except `/admin/login`.** Any new
   admin form must include `<input type="hidden" name="csrf_token"
   value="{{ csrf_token }}">`.
10. **Waitress runs with one thread.** Multi-threaded would let two
    commits race and violate (1).
11. **`session.lock` must not be copied into the staging dir during
    share/checkpoint.** Minecraft holds an exclusive lock on it during
    play; copying fails with FileSystemException on Windows.
    `WorldStripper.copyTree` consults `ExcludeRules.isExcluded` at copy
    time precisely for this.
12. **Auto-GC's "live" set must include every object referenced by a
    `manifest_objects` row whose `manifest_hash` is in `world_versions`,
    AND every manifest referenced by `world_versions`.** Missing either
    causes objects/manifests to disappear from disk while still being
    needed.

---

## 16. Spec deviations / decisions worth knowing

We diverged from the original spec in several places. Document them so
the next person doesn't accidentally "fix" them:

| Spec said | We did | Why |
|---|---|---|
| MVP = whole-world archive upload (V1); manifest-based (V2/V3) is future work | Jumped straight to content-addressed manifest + objects (V3 equivalent). No zip flow remains. | Manifest+objects is the right architecture and the spec acknowledged that; with a fresh deployment we had no migration cost. |
| Lease durations from server-wide env vars (`LEASE_DURATION_SECONDS`, `HEARTBEAT_INTERVAL`) | Per-lease contract, declared by the client at acquire time, clamped server-side | Better matches per-client cadence variation |
| Whole-world zip download endpoint | Removed; downloads via manifest+objects | No reason to keep the V1 path |
| Soft-delete of worlds with recoverable retention | Hard-delete (rows gone, audit preserved, objects orphan-collected by GC) | Simpler; deletion is admin-only and confirmed |
| Manual pinning of important versions | Not implemented | Retention is conservative (50 versions); no real use case has driven this |
| External metadata directory (`.minecraft/sharedworld/worlds/<world_id>/`) | Not implemented; only the in-save-folder marker | Spec wanted it for resilience to folder rename — we never built it. Known gap. |
| Per-block / region-aware chunking (V4) | Not implemented | Significant engineering, low priority while users are single-digit |
| Separate "Shared Worlds" section at top of world list | Inline badges on the existing list | Less screen-rebuilding, badges are the teaching surface for state |
| Spec didn't mention auto-checkpoints | Built them with a pointer-only model (don't bump version) | Mid-play loss window was the most concrete user-facing pain. Pointer model keeps the version history clean. |
| Spec didn't mention per-world ACLs in detail | Built owner/player roles with admin grant/revoke UI | First real "more than one user" requirement |
| `level.dat/Data/Player` stripping | Implemented — promoted to `playerdata/<host-uuid>.dat`, stripped from upload | So the golden world isn't hostable-as-someone-else's-inventory |
| Server admin = separate user system | `users.is_admin = 1` flag on the same user table | One credential per user; admin is a property, not a separate identity |
| Bearer tokens stored as sha256 hashes; plaintext shown once | Same. Standard pattern. Plaintext is in `/admin/users/new` flash messages only |
| `Caddy` from Debian apt repo | Cloudsmith apt repo's `armhf` binary requires ARMv7; on Pi Zero W (ARMv6) it segfaults with "Illegal instruction". Solution: replace `/usr/bin/caddy` with the official ARMv6 build from `caddyserver.com/api/download?os=linux&arch=arm&arm=6` | Pi Zero W footgun specific to the official Debian package |

---

## 17. Suggested next work

### Done since the MVP handoff (v1)

These were the v1 release batch. Listed here so the next reader knows
what's *not* a missing feature; the rest of this section is what's
still open.

- **Mod-set drift detection** — `ModSet` snapshot + `mod_set_hash` /
  `mod_set` columns on `worlds`; PreLaunchScreen gates joinWorld behind
  `ModSetWarningScreen` (resolves mod IDs to display names) when the
  playing client's mods don't match the world's recorded set.
- **External metadata directory** — `<gameDir>/sharedworld/worlds/<id>/meta.json`
  side index keyed by world id. Survives folder copies / detects
  duplicates / O(1) reverse-lookup. Lazy-migrates from in-save markers
  on first call.
- **Invite system** — `world_invites` table, single-use 5-digit codes
  with 5-minute TTL, in-game generate/redeem screens, dashboard pin /
  revoke, rate-limit lockout (5 failures / 15 min).
- **Version pinning** — `pinned` column on `world_versions`; dashboard
  Pin / Unpin buttons; retention pruning excludes pinned rows entirely.
- **Multi-object PUT** — `POST /api/objects/_batch` framed binary
  endpoint, 4 MiB batches in `WorldSync.uploadFromDir` (small enough
  to emit several progress updates per first-share).
- **Byte progress on upload + download** — `Uploading 7/13 · 12.3 MiB
  / 24.1 MiB` style messages, rendered both in `ShareProgressScreen`
  and in `SaveQuitOverlay` (overlaid on vanilla's "Saving world…" screen).
- **`ShareProgressScreen`** — full-screen progress modal for closed-world
  share with a manual Continue button (avoids vanilla's
  `LevelStorageSource` race that previously hid the freshly-shared
  world until restart).
- **`SaveQuitOverlay`** — composite overlay on top of vanilla's
  Save & Quit screen; live status from `OverlayActivity` + elapsed
  counter, since the client main thread is blocked during
  `mc.clearLevel()` we can't replace the screen.
- **`LeaseLostScreen`** — 30-second grace window after heartbeat fails,
  then force-disconnect modal: "Quit — recover on next launch" / "Quit
  — discard local changes". Treats lease loss as a session-ending event
  rather than letting the player drift offline.
- **Friendlier error messages** — `SharedWorldMod.friendlyErrorMessage`
  classifies common `SyncException` status codes (401/403/404/409/423/429/5xx)
  into human sentences; wired into the toast/error display sites that
  weren't already going through `PreLaunchScreen.friendlyError`.
- **Enriched `/api/health`** — adds `leased_count`, `dirty_count`,
  `live_bytes`, `last_commit_at`. Drives the headline strip and lets
  uptime monitors see real liveness signal.
- **Dashboard backup widget** — newest file under `<data_dir>/../backups/`
  age + size; turns orange at 25 h, red at 48 h.
- **Integration test rig** — 23 scenarios in `shared-world-core/src/test/java/`
  covering share, commit, checkpoint, recovery, mod-set drift, invites,
  batch PUT, retention/GC, health, round-trip upload/download, and
  the §15 invariants (hash mismatch, base_version drift, stolen lease
  token, manifest with missing object). Boots a real Python subprocess
  per test against a tmpdir.

### v1.1.0 — locked scope ("finished mod")

1. **V4 region-aware chunking.** Decompose `.mca` files into their 1024
   chunks and content-address per chunk. A single block change re-uploads
   ~4 KiB instead of ~5 MiB. 100–500× bandwidth win on per-block edits
   — drops Save & Quit / checkpoint time from "noticeable pause" to
   "you didn't even see the overlay". A week of careful work. This is
   the headline of 1.1.0.

### v1.1.0 — maybe

2. **Owner controls on EditWorldScreen.** Inline ACL list + invite
   shortcut + checkpoint-interval slider, so routine actions don't
   require the web dashboard. Cheap if it goes in; cuttable if (1)
   overruns.

### Explicitly dropped (do not re-add)

These were on the v1 "next work" list and have been deliberately
removed from the roadmap. If a future reader thinks one of these is a
good idea, treat it as a fresh proposal, not a pending task:

- **Launch toast ("X started playing Y")** — not wanted.
- **Pi Zero 2W / Pi 4 hardware upgrade** — declined by owner.
- **USB SSD for data dir** — declined by owner.
- **Read-only "spectate" mode** — not wanted.
- **Branching** (fork at vN into parallel lineages) — not wanted.
- **Headless-MC end-to-end automation test** — not wanted; the
  Java-side integration test rig in `shared-world-core` is the
  regression surface.

---

## 18. Operational checklist (Pi deployment)

```
[x] systemd unit pointing at waitress-serve, restart=on-failure
[x] SHARED_WORLD_DATA on the SD card (or USB SSD if upgraded)
[x] SHARED_WORLD_SECRET_KEY auto-generated; secret_key.bin captured by backup
[x] At least one user created and granted admin via CLI
[x] At least one non-admin user per real player
[x] TLS termination via Caddy + Let's Encrypt (TLS-ALPN-01)
[x] Backup plan — daily 03:00 cron, 14-day retention, includes sqlite + WAL + objects + manifests + secret_key
[x] Retention: SHARED_WORLD_RETAIN_VERSIONS=50 (default); auto-GC after every commit
[x] Tokens distributed via secure channel — these are equivalent to passwords
[x] Recovery flow tested in dev — kill mid-play, confirm DIRTY appears in dashboard,
    confirm Resume in next launch
[ ] (Optional) Pi Zero 2W or USB SSD upgrade — current Pi Zero W is workable but slow
[ ] (Optional) Off-Pi backup — rsync /backups/ to a separate machine
```

---

## 19. Glossary

| Term | Meaning |
|---|---|
| **World ID** | Server-issued stable identifier (e.g. `Y4EY_OaaCU8CdLyl`). Distinct from the local save folder name. |
| **Manifest hash** | sha256 of canonical-JSON manifest bytes. The manifest IS its hash. |
| **Object hash** | sha256 of a single file's bytes. The unit of dedup. |
| **Lease** | Time-bounded right to play and commit a world. Has a token + expiry. |
| **Lease contract** | Heartbeat interval + lease window declared by the client at acquire time. |
| **Recovery / DIRTY** | A lease that ended without a clean commit. Owner has the only key (or admin overrides). |
| **Checkpoint** | Mid-play autosave. Stored as a pointer on the worlds row, NOT a version row. Survives DIRTY. Cleared on commit / discard / admin promote. |
| **Promote checkpoint** | Admin action: turns the autosave pointer into a real `world_versions` row, clears DIRTY. |
| **Marker file** | `sharedworld.json` in the save dir. Flags the save as managed and stores `{world_id, server_url, display_name, local_version, last_manifest_hash}`. |
| **Force-release / Clear-recovery / Promote-checkpoint / Delete-world** | Admin overrides on the world-detail page. Audited. |
| **Dev mode** | Server has no users registered → all API requests anonymous, body-supplied account trusted. Localhost-only. |
| **Auth mode** | Server has at least one user → bearer required, body identity claims ignored. ACLs enforced. |
| **ACL roles** | `owner` (auto-granted to creator, can't be revoked from UI) or `player` (admin-granted). Admins bypass. |
| **GC** | Mark-and-sweep deletion of unreferenced objects + manifests. Runs after commit/rollback/world-delete and on startup. CLI: `python sync_server.py gc-objects`. |
| **DuckDNS** | Free dynamic-DNS service. Pi runs a cron job every 5 min curling the update URL to keep the public name pointed at the home WAN IP. |

---

## 20. Questions to ask the previous owner (= me)

1. "Why is `level.dat_old` skipped during the Data/Player promote?" →
   It's a snapshot of the previous save and shouldn't overwrite the
   canonical `playerdata/<uuid>.dat`. Only the live root `level.dat` is
   the source of truth.
2. "Why does `_lazy_transition` run on `list_worlds`?" → So the
   SelectWorldScreen badges reflect current state, not stale `LEASED`
   for a world whose lease actually expired. Cheap enough at MVP scale.
3. "Why do checkpoints not bump `current_version`?" → A 1-hour session
   was producing v1..v12 of version-history noise. Checkpoints are
   scaffolding the player accumulates during a session; only Save & Quit
   advances the published version.
4. "Why is the admin Promote-Checkpoint button gated to DIRTY only?" →
   If the holder is still actively playing, promoting their autosave
   races their next checkpoint. DIRTY means the holder is verifiably
   disconnected.
5. "Why TLS-ALPN-01 and not HTTP-01?" → HTTP-01 needs port 80 forwarded.
   We document port 80 as optional. TLS-ALPN-01 piggybacks on port 443,
   which is already forwarded for the actual service.
6. "Why is dashboard meta-refresh 15s, not 5s?" → Pi Zero W SD card load.
   15 s is the sweet spot between live-feel and overhead.
7. "Why does the mod use HTTP/2?" → Object PUTs during a first share
   open 38 individual HTTP requests. Pre-HTTP/2 that meant 38 TLS
   handshakes; ~2 s of pure crypto on Pi Zero W. HTTP/2 multiplexes
   them onto one connection.

Good luck. The system is small, the invariants are tight, and most of
the surprise complexity is in the mod-side UI integration with vanilla
NeoForge events. Once the lease/state-machine model clicks, the rest of
the code reads straight.
