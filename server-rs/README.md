# The sync server in Rust

Does the same as the Python server in [server/](../server), for machines where
that one needs too much memory and power. Same API, so every version of the mod
works with it. Same data folder, settings, commands and dashboard, so you can
switch to it and back at any time.

Measured with `measure.py` on a 4-core cloud machine with the `small` profile
and a world of 86 MB. Single runs, so treat small differences as noise. Nobody
has measured it on a real Pi yet.

| | Python | Rust |
|---|---|---|
| Memory after starting | 44 MB | 7 MB |
| Memory after three saves and a download | 70 MB | 20 MB |
| Processor time to start | 0.20 s | under 0.01 s |
| Processor time for the first save | 2.25 s | 0.68 s |
| Processor time for a save with 300 changed chunks | 0.13 s | 0.05 s |
| Processor time to download the world | 0.93 s | 0.15 s |
| Processor time for 500 status checks | 0.49 s | 0.06 s |
| Times it wakes the processor while nobody plays | about once a second | never |

## Switching a Raspberry Pi to it

This is for a Pi set up as in [docs/deploy.md](../docs/deploy.md).

1. Build it on another computer with Linux, macOS or WSL, and
   [Rust](https://rustup.rs). Building on a Pi Zero would take hours.

   ```bash
   python3 scripts/rust_checks.py pi
   ```

   That makes `server-rs/target/pi/shared-world-server-armv6`, which runs on
   every Pi, and `-arm64` for a Pi with a 64-bit system.

2. Copy it to the Pi as `/tmp/shared-world-server`, then on the Pi:

   ```bash
   sudo install -m 0755 /tmp/shared-world-server /srv/shared-world/shared-world-server
   sudo -u sharedworld /srv/shared-world/shared-world-server tune
   ```

   `tune` shows what it makes of the Pi, and proves that it runs there.

3. Make a backup, with either server:

   ```bash
   sudo -u sharedworld env SHARED_WORLD_DATA=/srv/shared-world/data \
        /srv/shared-world/shared-world-server backup /backups/before-rust
   ```

4. Tell systemd to start it instead of the Python server:

   ```bash
   sudo mkdir -p /etc/systemd/system/shared-world.service.d
   printf '[Service]\nExecStart=\nExecStart=/srv/shared-world/shared-world-server serve\n' |
       sudo tee /etc/systemd/system/shared-world.service.d/rust.conf
   sudo systemctl daemon-reload
   sudo systemctl restart shared-world
   ```

To go back to the Python server, delete `rust.conf`, then run the last two
commands again. Nothing needs converting, and nobody has to sign in again.

Only one server at a time can use a data folder. The second one waits until the
first has stopped.

## What is different

- It doesn't write `logs/perf.jsonl`, which spares the SD card. The dashboard
  shows the last 1,000 requests since it started. `SHARED_WORLD_PROFILER=off`
  turns that off too.
- It handles up to 16 requests at once with the `small` profile, and 32 with
  `standard`. So a slow upload doesn't keep others waiting on a Pi Zero either.
- `SHARED_WORLD_UPLOAD_CHUNK` does nothing.
- `restore` refuses to run while a server uses the data folder.
- It is stricter with nonsense that no mod sends, such as a number for a name.

## Changing it

A change to what the server does goes into both servers. These keep them the
same:

- The dashboard's pages and styles are the files in `server/`, built into the
  program. So is the version number. The tables are a copy, in `src/schema.sql`.
- The Python server's tests also run against this one.
  [rust_server.py](../server/tests/rust_server.py) explains how. They skip what
  is about the inside of the Python server.
- `test_rust_matches_python.py` sends random requests to both and compares the
  answers.
- `test_rust_server.py` compares the addresses and tables, and covers full
  disks, crashes and power cuts.

```bash
python3 scripts/rust_checks.py server     # all of that
python3 scripts/rust_checks.py library    # the mod's tests, against this server
```

Where to find things in `src/`:

| File | What it does |
|---|---|
| `routes.rs` | Every address, and who may use it |
| `http.rs` | Reading requests and sending answers |
| `worlds.rs` | Worlds, leases, saves and invites |
| `store.rs`, `manifest.rs` | Uploads and downloads |
| `index.rs` | Remembers which objects are stored and which manifest needs them, in a few bytes each |
| `gc.rs`, `recovery.rs` | Cleanup, and repairs when starting |
| `admin.rs`, `pages.rs` | The dashboard |
| `cli.rs` | The commands |
