# Choosing settings for your hardware

You probably don't need to change anything. The server looks at the machine
when it starts and picks one of two profiles. The mod asks the server how many
transfers to run, so players have nothing to set up either.

To see what it picked, and why:

```bash
python sync_server.py tune
```

The admin dashboard's **Config** page shows the same settings.

| Your server | Profile picked | Do anything? |
|---|---|---|
| Pi Zero W, first-generation Pi, or under 700 MB of memory | `small` | No |
| Newer Pi, home PC or home server | `standard` | No |
| Azure or another cloud machine with 1 GB or more | `standard` | No |

On a small machine, the [Rust server](../server-rs/README.md) makes the biggest
difference. It reads the same settings, but uses 16 threads for `small` and 32
for `standard`, because one of its threads costs almost nothing.

## What the settings do

Set these as environment variables for the server, then restart it. The ones
you leave out keep the profile's value.

| Setting | `small` | `standard` | What it does |
|---|---|---|---|
| `SHARED_WORLD_PROFILE` | | | `auto` (default), `small` or `standard`. |
| `SHARED_WORLD_THREADS` | 1 | 8 | How many requests the server handles at once. |
| `SHARED_WORLD_PARALLEL_TRANSFERS` | 1 | 4 | How many uploads or downloads each player runs at once. |
| `SHARED_WORLD_SAFE_WRITES` | 0 | 1 | Wait for the disk before telling a player their save is done. |

A player can override the number of transfers with `parallel_transfers` in the
mod config. `0` means "let the server choose". Use `1` if saving makes other
things on your connection stutter.

## What the Pi Zero W choices cost on a faster machine

The server used to behave like `small` everywhere. These results are for an
85 MB test world of 16,384 chunks, on a 4-core cloud machine with simulated
network delay. They are single runs, so treat small differences as noise.

**One request at a time.** While players were uploading, everyone else waited
in a queue. A status check took 238 ms with one thread and 4 ms with eight.
On a Pi Zero W a single batch of uploads can take seconds, and it has only one
core, so more threads would not help there.

**One transfer at a time.** Each batch had to finish its round trip before the
next began, so the distance to the server mattered.

| Connection | Upload, before | Upload, `standard` | Download, before | Download, `standard` |
|---|---|---|---|---|
| Home broadband (20 up / 100 down Mbit/s, 30 ms) | 39 s | 36 s | 10.4 s | 7.2 s |
| Fast fibre (1 Gbit/s, 30 ms) | 4.4 s | 5.8 s | 4.0 s | 2.0 s |
| Unlimited speed, far away (100 ms) | 6.3 s | 5.6 s | 9.5 s | 3.5 s |

On home broadband, the upload speed you pay for is the limit and no setting
gets around it. On a very fast connection, uploads are slightly slower because
of safe writes, below.

**Not waiting for the disk.** After a power cut, the server could lose saves
it had already confirmed, or keep damaged copies of new chunks. Waiting adds
about 1.3 seconds to the first share of the test world, and much less to later
saves, which only send what changed. `small` leaves this off because flushing
an SD card is slow. **If your Pi loses power now and then, turn it on.**

Nobody has measured these settings on a Pi Zero W yet. `small` keeps the
behaviour that was tuned on one.

## Settings that don't depend on speed

| Setting | Default | When to change it |
|---|---|---|
| `SHARED_WORLD_RETAIN_VERSIONS` | 50 | Raise it if you have disk to spare and want a longer history. |
| `SHARED_WORLD_GC_SAFETY_SECONDS` | 21600 (6 hours) | Raise it if a first upload could take longer than this. Cleanup leaves anything newer alone. |
| `checkpoint_interval_seconds` (mod) | 300 | Lower it to lose less when a game crashes. Each checkpoint sends only what changed. |
