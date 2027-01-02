# Deploying Shared World

This document covers what you need to run the sync server in production-ish
conditions: a systemd unit on a Pi (or any Linux box), TLS termination via
either Caddy or nginx, and a regular backup schedule.

## Day-to-day deploy (one command)

For routine releases the entire flow is wired into `deploy.ps1` at the
repo root. Run from Windows:

```powershell
.\deploy.ps1
# or, if PowerShell ExecutionPolicy is restrictive:
.\deploy.cmd
```

It needs to know where your server is. Put that in `.claude/deploy.psd1`, which
git ignores:

```powershell
@{
    PiHost   = "user@192.0.2.20"
    Hostname = "worlds.example.org"
}
```

What it does, in order:

1. Sanity-checks the repo root, the ssh key, and `.claude/pass`.
2. Warns about uncommitted changes (Pi pulls from `origin/main`, so
   any unpushed work won't deploy).
3. `git push` if HEAD is ahead of origin.
4. Builds every mod jar via `./gradlew :shared-world:buildAll`.
5. `scp` the jars + `dist/sw-update.sh` to `/tmp/` on the Pi.
6. `ssh` into the Pi and run `sudo -S -p '' bash
   /tmp/sw-update.sh`, with the sudo password piped from
   `.claude/pass` (single line, gitignored — never commit it).
7. Hit `https://<host>/api/health` and `/mod/updates.json` from
   Windows to verify the server came back up.

Useful flags:

- `-SkipBuild` — reuse the existing jars (fast iteration on Pi-side
  config/scripts).
- `-SkipPush` — don't push; deploy whatever's already on origin.

The Pi-side `sw-update.sh` is idempotent — re-running with no
changes is a no-op. It:

- Pulls latest `origin/main` into `/srv/shared-world/repo`.
- `install`s the Python files into `/srv/shared-world/`.
- `pip install`s `requirements.txt` into the venv.
- Stages any `/tmp/sharedworld-*.jar` into `/srv/sharedworld-mods/`
  and copies `deploy/mods/updates.json` alongside, for mods up to 1.2.0.
- Diffs `deploy/Caddyfile` against `/etc/caddy/Caddyfile`, swaps +
  reloads only if they differ.
- Restarts `shared-world.service`.
- Curls `/api/health` internally as a smoke check.

## Releasing a new mod version

1. Make the GitHub release by merging a release pull request into `main`. See
   [releasing.md](releasing.md).
2. `git switch main`, `git pull`, then `.\deploy.ps1`. The Pi always runs
   `main`, so the script refuses to build the mod from any other branch.

Players' games don't ask your server about updates; they ask GitHub. See
[How players hear about updates](releasing.md#how-players-hear-about-updates).
Mods up to 1.2.0 still read `https://<host>/mod/updates.json`, so keep serving
it until everyone you play with has updated.

Caddy also serves the jars at
`https://<host>/mod/sharedworld-<version>-<loader>-<minecraft>.jar`, without a
login because the mod isn't a secret.

## Sizing

The sync server is small: one Python process, one SQLite database and a folder
of files. A Pi Zero W works but is slow. Any home PC, home server, or the
smallest cloud machine is comfortable. Run `python sync_server.py tune` to see
what the server makes of a machine, and see [tuning.md](tuning.md).

Disk: budget the size of your world × ~3 (active world + a few retained
versions, mostly dedup'd). The default `SHARED_WORLD_RETAIN_VERSIONS=50`
keeps the most recent 50 version rows; objects no longer referenced are
auto-GC'd on each commit. For a 200 MiB world played daily that's roughly
500 MiB–1 GiB of long-term disk.

## systemd unit

Save the following as `/etc/systemd/system/shared-world.service`:

```ini
[Unit]
Description=Shared World sync server
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=sharedworld
Group=sharedworld
WorkingDirectory=/srv/shared-world
Environment=SHARED_WORLD_DATA=/srv/shared-world/data
# Speed settings are picked for the hardware. To override: docs/tuning.md.
# Environment=SHARED_WORLD_PROFILE=standard
# Environment=SHARED_WORLD_RETAIN_VERSIONS=50
# Environment=SHARED_WORLD_MAX_OBJECT_BYTES=67108864
# Environment=SHARED_WORLD_AUTO_GC=1
ExecStart=/srv/shared-world/.venv/bin/python sync_server.py serve
Restart=on-failure
RestartSec=5
# Don't let runaway logging fill the SD card.
StandardOutput=append:/var/log/shared-world.log
StandardError=append:/var/log/shared-world.log

[Install]
WantedBy=multi-user.target
```

A few non-obvious bits:

- **Use `sync_server.py serve`, not `waitress-serve`.** `serve` creates and
  upgrades the database, repairs the store after a crash or power cut, and
  picks settings for the hardware. Units from before `serve` existed still
  work, but skip all of that.
- **Run one server process per data folder.** Several threads are fine, but
  two processes would each keep their own idea of what is stored.
- **Bind to `127.0.0.1`, not `0.0.0.0`.** TLS termination happens in
  nginx/Caddy upstream; the Flask process itself never speaks to the
  internet directly.

Set up a dedicated user and the venv:

```bash
sudo useradd -r -s /bin/false -d /srv/shared-world sharedworld
sudo mkdir -p /srv/shared-world/data /var/log
sudo chown -R sharedworld:sharedworld /srv/shared-world /var/log/shared-world.log
cd /srv/shared-world
sudo -u sharedworld python -m venv .venv
sudo -u sharedworld .venv/bin/pip install -r /path/to/repo/server/requirements.txt
sudo cp /path/to/repo/server/sync_server.py .
sudo cp -r /path/to/repo/server/templates .
sudo cp /path/to/repo/server/perf.py .
sudo cp /path/to/repo/server/tuning.py .
sudo cp -r /path/to/repo/server/static .
# Create the first user BEFORE starting. This also creates the database, and
# until a user exists the API accepts requests without a token.
sudo -u sharedworld env SHARED_WORLD_DATA=/srv/shared-world/data \
     .venv/bin/python sync_server.py create-user alice
sudo -u sharedworld env SHARED_WORLD_DATA=/srv/shared-world/data \
     .venv/bin/python sync_server.py grant-admin alice
sudo systemctl daemon-reload
sudo systemctl enable --now shared-world
```

Verify with `journalctl -u shared-world -f`.

## log rotation

systemd's `append:` flag doesn't rotate. Drop this in
`/etc/logrotate.d/shared-world`:

```
/var/log/shared-world.log {
    weekly
    rotate 8
    compress
    delaycompress
    missingok
    notifempty
    copytruncate
}
```

`copytruncate` is the safe choice for an append-mode stdout pipe —
otherwise systemd keeps writing to the rotated-away inode.

## TLS via Caddy (recommended)

Caddy gets you Let's Encrypt + HTTPS + automatic renewal. The full
production config lives in [`deploy/Caddyfile`](../deploy/Caddyfile)
and opens two separate doors to the sync server:

- **Port 443, for players.** Forward this one on the router. It passes on
  only the API paths the mod uses, plus the public `/mod/*` downloads.
  Everything else, including `/admin` and `/api/admin/*`, is a 404 for
  everyone, even with an admin's token. API calls also need an
  `Authorization: Bearer …` header (except `/api/health`), and invite codes
  and API calls are rate limited.
- **Port 8090, for the admin dashboard.** Open `http://<Pi's address>:8090/`.
  **Never forward this port.** Only the Pi itself and the addresses in
  `SHARED_WORLD_ADMIN_FROM` can use it; other devices are refused, including
  ones on the home network. It is plain HTTP, so prefer the VPN, which adds
  encryption. A device let in without the VPN sends its sign-in unprotected
  over the local network, which matters if the Wi-Fi has no password.

Port 80 isn't needed: certificates renew over 443.

A new API endpoint stays closed to players until it is added to `@player` in
the Caddyfile. `server/tests/test_edge_config.py` fails until you decide.

Rate limiting uses the `caddy-ratelimit` module, which needs a Caddy build
with the plugin included (see below).

Install:

```bash
sudo cp deploy/Caddyfile /etc/caddy/Caddyfile
# Set the hostname Caddy answers on (so the file has no host secrets):
echo 'SHARED_WORLD_HOSTNAME=sharedworld.example.com' \
  | sudo tee -a /etc/default/caddy
# Who may open the dashboard: your VPN network, then any single devices.
echo 'SHARED_WORLD_ADMIN_FROM="10.0.0.0/24 192.0.2.10"' \
  | sudo tee -a /etc/default/caddy
sudo systemctl reload caddy
```

Caddy fetches a cert on first start, serves on 443, and renews
automatically.

### Building Caddy with rate limiting (ARMv6 / Pi Zero W)

The stock Caddy package doesn't include `caddy-ratelimit`. Cross-compile
from a dev machine using [xcaddy](https://github.com/caddyserver/xcaddy):

```bash
# One-time: install xcaddy.
go install github.com/caddyserver/xcaddy/cmd/xcaddy@latest

# Cross-compile for ARMv6 (Pi Zero W). Static binary, no libc dependency.
GOOS=linux GOARCH=arm GOARM=6 CGO_ENABLED=0 \
  xcaddy build v2.11.3 \
  --with github.com/mholt/caddy-ratelimit \
  --output dist/caddy-armv6

# Deploy: scp, atomic swap, reload.
scp dist/caddy-armv6 pi:/tmp/caddy
ssh pi 'sudo install -m 755 /tmp/caddy /usr/bin/caddy.new \
         && sudo mv /usr/bin/caddy.new /usr/bin/caddy \
         && sudo systemctl reload caddy'
```

Adjust `v2.11.3` to match whatever the Pi is running today
(`caddy version` on the Pi). The output binary should be
`statically linked ARM EABI5` — `file dist/caddy-armv6` confirms it
before deploying.

Roll back to the stock package if needed:

```bash
sudo apt-get install --reinstall caddy
sudo systemctl reload caddy
```

If you do NOT want to build a custom Caddy, comment out the
`order rate_limit` line and both `rate_limit { … }` blocks in the
Caddyfile, and you'll still have the path list and the bearer check.

## TLS via nginx

If you already run nginx and don't want to add Caddy, use this server
block (assumes certbot has already issued certs for the host). Unlike the
Caddy config, it forwards every path, so the admin sign-in page is reachable
by anyone who can reach this port:

```nginx
server {
    listen 443 ssl http2;
    server_name sharedworld.example.com;

    ssl_certificate     /etc/letsencrypt/live/sharedworld.example.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/sharedworld.example.com/privkey.pem;

    # Object uploads can be large; raise the default 1 MiB cap.
    client_max_body_size 1g;

    # Stream the request body to upstream instead of buffering it to a
    # temp file. The sync server streams reads from request.stream; the
    # upstream buffer would otherwise materialise an entire object PUT
    # to disk before forwarding it.
    proxy_request_buffering off;
    proxy_buffering off;
    # World saves can take a while to upload on slow links. Default 60s
    # cuts off legitimate uploads of large worlds on slow uplinks.
    proxy_read_timeout    900;
    proxy_send_timeout    900;

    location / {
        proxy_pass http://127.0.0.1:5000;
        proxy_set_header Host              $host;
        proxy_set_header X-Real-IP         $remote_addr;
        proxy_set_header X-Forwarded-For   $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        # Don't let nginx try to clip the bearer token.
        proxy_pass_request_headers on;
    }
}

# Redirect bare http to https.
server {
    listen 80;
    server_name sharedworld.example.com;
    return 301 https://$host$request_uri;
}
```

The `proxy_request_buffering off;` line is the load-bearing one for
this app — without it, nginx will buffer multi-hundred-megabyte object
uploads to /tmp before forwarding, defeating the streaming-write design
and chewing through Pi disk.

## The Rust server

[server-rs](../server-rs/README.md) is a server that does the same with much
less memory and processor time. It is one file, and works with everything on
this page: the same data folder, commands, port and settings. Its README says
how to switch a Pi to it, and back. `deploy.ps1` and `sw-update.sh` don't
update it yet; they only update the Python server beside it.

## Backups

Use the built-in CLI:

```bash
# Live snapshot of /srv/shared-world/data → /backups/2026-05-13/
sudo -u sharedworld /srv/shared-world/.venv/bin/python \
     /srv/shared-world/sync_server.py backup /backups/2026-05-13
```

The `backup` command uses SQLite's online backup API and copies the
object/manifest trees while the server is live — no downtime, no lock
contention beyond per-page read locks. Output layout:

```
/backups/2026-05-13/
├── MANIFEST.json            ← backup metadata
├── shared_world.sqlite      ← consistent snapshot
├── secret_key.bin           ← so admin sessions survive a restore
├── objects/                 ← content-addressed blobs
└── manifests/               ← canonical-JSON manifests
```

Hook it into cron — daily 03:00 example, with 14-day retention:

```cron
0 3 * * * sharedworld /srv/shared-world/.venv/bin/python /srv/shared-world/sync_server.py backup /backups/$(date +\%Y-\%m-\%d) && find /backups -mindepth 1 -maxdepth 1 -type d -mtime +14 -exec rm -rf {} +
```

Off-host: `rsync /backups/ user@offsite:/path/` or pipe to S3/B2.

## Restoring

Stop the server first:

```bash
sudo systemctl stop shared-world
sudo -u sharedworld /srv/shared-world/.venv/bin/python \
     /srv/shared-world/sync_server.py restore /backups/2026-05-13 --force
sudo systemctl start shared-world
```

The restore CLI refuses to run if a WAL sidecar file is present (it
assumes the server is still up). It also refuses to overwrite a
non-empty data dir unless you pass `--force`. The next server start
runs a row/file drift sweep so any divergence between the restored DB
and on-disk objects self-heals before the first request hits.

## Performance profiler

Every request flows through a lightweight WSGI middleware that records
`{method, path, status, duration_ms, spans, …}` into an in-memory ring
buffer (5,000 most recent), with a background daemon thread flushing
finished entries to `<DATA_DIR>/logs/perf.jsonl` (rotated at ~10 MiB).
Overhead is well under 1 ms per request — two `perf_counter()` calls and
a deque append on the hot path; disk I/O happens off-thread.

Named spans (defined inside hot functions: `manifest.validate`,
`manifest.db_insert`, `commit.tx`, `commit.gc`, `object.stream_write`,
etc.) attach inner timings to the parent request entry so you can see
what fraction of a slow commit was spent in each phase.

**Disable entirely** with `SHARED_WORLD_PROFILER=off`. Re-enable with
`=on` (the default).

Endpoints (admin session required):

- `GET /admin/api/perf?limit=100&before_id=…&route=…&min_ms=&since=`
  — JSON of recent entries, newest first. Cursor-paged via `before_id`.
- `GET /admin/api/perf/aggregates?window=3600` — per-route count / p50
  / p95 / p99 / max over the window.
- The admin dashboard renders a "Performance (last hour)" panel with
  per-route aggregates and the slowest 8 recent requests.

The JSONL file is grep-friendly:

```bash
# Show requests slower than 500ms in the last hour
jq -c 'select(.duration_ms > 500)' /var/log/sharedworld/perf.jsonl
# (or wherever <DATA_DIR>/logs/perf.jsonl lives — by default
#  /srv/shared-world/data/logs/perf.jsonl on the Pi)
```

## Health check

The sync server exposes `GET /api/health`:

```bash
curl -fsS https://sharedworld.example.com/api/health
# {"ok": true, "data_dir": "/srv/shared-world/data", "auth_required": true, …}
```

Suitable for uptime-kuma, Caddy's `health_uri`, or whatever you use.
The endpoint is unauthenticated and intentionally cheap (no DB writes).

## Things that will eventually bite you

1. **SD-card wear.** The Pi flushes WAL frequently. Consider an external
   USB SSD for `SHARED_WORLD_DATA` if your card is more than a year old.
2. **Backup-only-to-same-disk.** If `/backups/` is on the same SD card
   as `/srv/shared-world/data/`, a card failure loses both. Always pull
   backups off the Pi.
3. **`secret_key.bin` left out of backups.** The included `backup`
   command captures it. If you build your own (e.g. `rsync`), include
   that file or every admin session invalidates after a restore.
4. **Token leakage in logs.** The server doesn't log bearer tokens, but
   if you put a custom proxy in front it might. Audit your nginx
   `access_log` format before enabling it.
