# Shared World

Single-writer Minecraft world sync. One player holds the lease, plays the
world, and on Save & Quit their changes are uploaded and committed to a
central sync server before the lease is released. Mid-play **auto-checkpoints**
shrink the loss window if a session dies without a clean save; **invites** add
new players to a world via a 5-digit code; **mod-set drift detection** warns
when the playing client's mod set differs from what the world was last
committed with.

- **Mod targets:** Fabric and Forge on Minecraft 1.20.1, Fabric and NeoForge
  on 1.21.1, 1.21.11 and 26.4.1. The Fabric versions need Fabric API.
- **Server target:** anything from a Raspberry Pi Zero W to a home PC or cloud
  machine. It picks settings for the hardware by itself; see
  [docs/tuning.md](docs/tuning.md). (Python 3 + Flask + SQLite + Waitress)

The full operational reference is in **[handoff.md](handoff.md)** — read that if
you're picking the project up. This README is the quick-start summary.

## Repository layout

```
mod/
  shared-world-core/          Pure-Java protocol/sync library (no Minecraft deps)
                              Hashing, manifest, content-addressed object store,
                              HTTP client, wire DTOs, lease records.
  shared-world/               The mod itself, one source tree for every Minecraft
                              version and loader. See docs/minecraft-versions.md.
  build.gradle, gradle/...

server/
  sync_server.py              Flask app: API, dashboard, schema, CLI subcommands.
  templates/                  Jinja2 admin dashboard templates.
  static/style.css            Dark-mode admin styling.
  tests/                      Pytest suite (50+ tests).

server-rs/                    The same server in Rust, for small machines such as
                              a Pi Zero W. See server-rs/README.md.

docs/
  deploy.md                   Step-by-step Pi production deployment runbook.
  releasing.md                How to cut a release, and Minecraft version support.

handoff.md                    One-document orientation for new developers.
```

## Building the mod

```powershell
cd mod
.\gradlew.bat :shared-world:buildAll                    # every jar, into build/jars
.\gradlew.bat :shared-world:1.21.1-neoforge:runClient   # ClientA dev launch
.\gradlew.bat :shared-world:1.21.1-neoforge:runClient2  # ClientB dev launch (separate gameDir)
```

The two `runClient*` tasks use stable offline UUIDs (`ClientA` / `ClientB`)
so they behave like two distinct Minecraft players.

Replace `1.21.1-neoforge` with any folder name in `mod/shared-world/versions`.
The built jars land in `mod/build/jars/`. Drop the matching one in
`.minecraft/mods/` for non-dev installs.

## Running the sync server

### Local dev

```powershell
cd server
python -m venv .venv
.\.venv\Scripts\Activate.ps1
pip install -r requirements.txt
python sync_server.py                                # http://127.0.0.1:5000
```

The server runs in **unauthenticated dev mode** as long as the `users` table is
empty. Register a user to flip into bearer-auth mode:

```powershell
python sync_server.py create-user alice --display-name "Alice"
# prints the token ONCE — paste into the client's
# config/sharedworld-common.toml under auth_token
python sync_server.py grant-admin alice
python sync_server.py list-users
python sync_server.py rotate-token alice             # invalidates the old token
python sync_server.py delete-user alice
```

Tokens are stored as sha256 hashes; the plaintext is only visible at issue
time. Once at least one user exists, identity for every API request comes from
the bearer header, not from anything in the request body.

The dashboard lives at `http://127.0.0.1:5000/admin/login` — log in with an
admin user's `user_id` + token.

### Production

See **[docs/deploy.md](docs/deploy.md)** for the full runbook. Summary:

- `python sync_server.py serve`, which prepares the database and runs Waitress
- systemd unit, restart on failure
- Caddy 2.x reverse proxy with TLS via Let's Encrypt (TLS-ALPN-01)
- DuckDNS for dynamic DNS
- Daily 03:00 backup cron with 14-day retention

Tuning env vars (all optional):

| Var | Default | Effect |
|---|---|---|
| `SHARED_WORLD_DATA` | `./dev-data` | Root for sqlite + objects/ + manifests/ |
| `SHARED_WORLD_MAX_OBJECT_BYTES` | 64 MiB | Largest single file in a world. Bigger ones are refused |
| `SHARED_WORLD_UPLOAD_CHUNK` | 1 MiB | Streaming read buffer size |
| `SHARED_WORLD_RETAIN_VERSIONS` | 50 | Keep last N versions per world (0 = disable) |
| `SHARED_WORLD_GC_SAFETY_SECONDS` | 21600 | How long cleanup leaves unfinished uploads alone |
| `SHARED_WORLD_PROFILE` | `auto` | `small` or `standard`: speed settings for the hardware. See [docs/tuning.md](docs/tuning.md) |
| `SHARED_WORLD_AUTO_GC` | 1 | Run object/manifest GC after every commit |
| `SHARED_WORLD_SECRET_KEY` | auto-generated | Flask session signing key |

## Running the tests

```powershell
cd server
pip install -r requirements-dev.txt
python -m pytest tests/ -q                           # 50+ tests
```

```powershell
cd mod
.\gradlew.bat :shared-world-core:test                # pure-Java unit tests
```

`python scripts/signoff.py` runs these and builds the mod. See
[docs/signoff.md](docs/signoff.md).

## Branches and releases

Work merges into `develop`. `main` holds only what has been released, and
merging a release into it publishes the mod and the server together as a GitHub
pre-release. See [CONTRIBUTING.md](CONTRIBUTING.md) and
[docs/releasing.md](docs/releasing.md).

## End-to-end smoke test

1. **ClientA**: world list → **Edit** → **Share to Sync Server**. Wait for the
   success toast.
2. The world gets a green badge in the world list. **Click Play**.
3. Build something. The bottom-right **Uploading checkpoint…** indicator
   flashes every `checkpoint_interval_seconds`. **Save & Quit** uploads the
   final commit.
4. **Dashboard**: refresh `/admin`. The world appears under *Right now* while
   leased, then in the worlds table after S&Q.
5. **Owner**: open the in-game **Shared Worlds browser** (↓ icon next to
   *Create New World*). Click **Invite** on the world row → a 5-digit code
   appears with a 5-min countdown. Share it.
6. **ClientB**: open the Shared Worlds browser, top-right **Redeem code**,
   paste the digits. The world appears in their list. They click **Get a copy**
   to download.
7. **ClientB**: Play → Save & Quit. The dashboard shows v2 of the world.

## License

[MIT](LICENSE). Two bundled tools keep their own: `server/static/htmx.min.js`
(0BSD) and the Gradle wrapper in `mod/` (Apache 2.0).

## Invariants

These are the rules the whole single-writer design depends on. Defended both
client-side and server-side; the server is authoritative.

- **At most one valid lease per world**, ever. Acquisition is atomic.
- A client may only play a managed world while holding a valid lease.
- The lease token is **re-checked at commit time**, not just at acquire time.
- `base_version` is **re-checked at commit time** (optimistic concurrency).
- The lease is **cleared in the same DB transaction** that bumps `current_version`.
- A partial or failed upload **never becomes the current version**.
- Local save folders are **caches** — on conflict, server wins.
- Checkpoints write to a pointer on the worlds row, **not** to a new version row,
  so a 1-hour session doesn't flood the version history with v1..v12.

See `commit_world` in [server/sync_server.py](server/sync_server.py) for the
authoritative implementation, and §15 of [handoff.md](handoff.md) for the full
list of things-not-to-regress.
