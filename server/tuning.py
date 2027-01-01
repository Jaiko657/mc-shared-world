"""Settings that depend on how fast the server's machine is.

Shared World was first built for a Raspberry Pi Zero W, and some choices that
suit it waste a faster machine. This module picks a profile when the server
starts, and environment variables override any part of it:

    SHARED_WORLD_PROFILE             auto (default) | small | standard
    SHARED_WORLD_THREADS             requests handled at once
    SHARED_WORLD_PARALLEL_TRANSFERS  uploads/downloads each player runs at once
    SHARED_WORLD_SAFE_WRITES         1 = wait for the disk before confirming a save

``python sync_server.py tune`` shows what was picked and why. See
docs/tuning.md for what each setting costs.
"""

from __future__ import annotations

import hashlib
import os
import platform
import time
from dataclasses import dataclass
from pathlib import Path

MAX_THREADS = 64
MAX_PARALLEL_TRANSFERS = 16
# Below this much memory, "auto" picks the small profile. The Pi Zero W and
# Zero 2 W have 512 MB, and the smallest common cloud machines have 1 GB.
SMALL_MEMORY_BYTES = 700 * 1024 * 1024


@dataclass(frozen=True)
class Tuning:
    profile: str
    reason: str
    threads: int
    parallel_transfers: int
    safe_writes: bool


#            threads, parallel_transfers, safe_writes
PROFILES = {
    "small": (1, 1, False),
    "standard": (8, 4, True),
}


def memory_bytes() -> int | None:
    """Installed memory, or None where Python can't tell (Windows)."""
    try:
        return os.sysconf("SC_PAGE_SIZE") * os.sysconf("SC_PHYS_PAGES")
    except (AttributeError, OSError, ValueError):
        return None


def detect_profile() -> tuple[str, str]:
    """Return (profile, reason) for this machine."""
    machine = platform.machine().lower()
    if machine.startswith("armv6"):
        return "small", "this is a Pi Zero W or first-generation Pi"
    memory = memory_bytes()
    if memory is not None and memory < SMALL_MEMORY_BYTES:
        return "small", f"this machine has {memory // (1024 * 1024)} MB of memory"
    return "standard", "this machine is faster than a Pi Zero W"


def _int_setting(env, name: str, default: int, low: int, high: int) -> int:
    raw = env.get(name, "").strip()
    if not raw:
        return default
    try:
        value = int(raw)
    except ValueError:
        value = None
    if value is None or not low <= value <= high:
        raise SystemExit(f"{name} must be a whole number from {low} to {high}, not {raw!r}")
    return value


def load(env=os.environ) -> Tuning:
    profile = env.get("SHARED_WORLD_PROFILE", "").strip().lower() or "auto"
    if profile == "auto":
        profile, reason = detect_profile()
    elif profile in PROFILES:
        reason = "set by SHARED_WORLD_PROFILE"
    else:
        raise SystemExit(
            f"SHARED_WORLD_PROFILE must be auto, {' or '.join(PROFILES)}, not {profile!r}")
    threads, parallel, safe = PROFILES[profile]
    return Tuning(
        profile=profile,
        reason=reason,
        threads=_int_setting(env, "SHARED_WORLD_THREADS", threads, 1, MAX_THREADS),
        parallel_transfers=_int_setting(
            env, "SHARED_WORLD_PARALLEL_TRANSFERS", parallel, 1, MAX_PARALLEL_TRANSFERS),
        safe_writes=bool(_int_setting(env, "SHARED_WORLD_SAFE_WRITES", int(safe), 0, 1)),
    )


def measure_hash_mb_per_second() -> float:
    """How fast one core checks uploaded data."""
    block = b"\0" * (1024 * 1024)
    digest = hashlib.sha256()
    done = 0
    start = time.perf_counter()
    while (elapsed := time.perf_counter() - start) < 0.5:
        digest.update(block)
        done += 1
    return done / elapsed


def measure_flush_ms(directory: Path) -> float:
    """Typical time for the disk to confirm one small write."""
    path = directory / f".flush-test.{os.getpid()}"
    times = []
    try:
        with open(path, "wb") as f:
            for _ in range(15):
                f.write(b"\0" * 4096)
                f.flush()
                start = time.perf_counter()
                os.fsync(f.fileno())
                times.append((time.perf_counter() - start) * 1000.0)
    finally:
        path.unlink(missing_ok=True)
    return sorted(times)[len(times) // 2]


def report(tuning: Tuning, data_dir: Path) -> str:
    """Plain-text explanation of the settings in use on this machine."""
    memory = memory_bytes()
    memory_text = f"{memory / 1024 ** 3:.1f} GB memory" if memory else "memory unknown"
    return "\n".join([
        f"This machine: {os.cpu_count() or 1} CPU core(s), {memory_text}, {platform.machine()}",
        f"  checks uploads at {measure_hash_mb_per_second():.0f} MB/s per core",
        f"  disk confirms a write in {measure_flush_ms(data_dir):.1f} ms",
        "",
        f"Profile: {tuning.profile} ({tuning.reason})",
        f"  SHARED_WORLD_THREADS={tuning.threads}",
        f"  SHARED_WORLD_PARALLEL_TRANSFERS={tuning.parallel_transfers}",
        f"  SHARED_WORLD_SAFE_WRITES={int(tuning.safe_writes)}",
        "",
        "To change one, set it in the server's environment and restart.",
        "docs/tuning.md explains what each one costs.",
    ])
