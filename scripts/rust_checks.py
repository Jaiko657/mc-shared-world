#!/usr/bin/env python3
"""Checks and builds of the Rust server in server-rs. Needs Rust from rustup.rs.

    server            its own tests, and the Python server's tests against it
    library           the mod's sync library against it, and that of older releases
    pi                build it for every Raspberry Pi, into server-rs/target/pi
"""
from __future__ import annotations

import os
import shutil
import subprocess
import sys
from pathlib import Path

import mod_checks
import old_mods

ROOT = Path(__file__).resolve().parent.parent
CRATE = ROOT / "server-rs"
# Has what tests need to set the clock and run cleanup. Never publish it.
TESTED = CRATE / "target/debug/shared-world-server"
PI = {
    "arm-unknown-linux-musleabihf": "armv6",  # Zero, Zero W and the first Pi; runs on all others too
    "aarch64-unknown-linux-musl": "arm64",  # with a 64-bit system
}


def run(*args, folder=CRATE, **env) -> bool:
    print("$", *args, flush=True)
    return subprocess.run([str(arg) for arg in args], cwd=folder, env={**os.environ, **env}).returncode == 0


def build_for_tests() -> bool:
    return run("cargo", "build", "--locked", "--features", "test-hooks")


def server() -> bool:
    return (run("cargo", "fmt", "--check")
            and run("cargo", "clippy", "--locked", "--all-targets", "--features", "test-hooks", "--", "-D", "warnings")
            # The one that players get is built without the hooks.
            and run("cargo", "clippy", "--locked", "--", "-D", "warnings")
            and run("cargo", "test", "--locked", "--features", "test-hooks")
            and build_for_tests()
            and run(sys.executable, "-m", "pytest", "tests", "-q", folder=ROOT / "server",
                    SHARED_WORLD_SERVER_BIN=str(TESTED)))


def library() -> bool:
    os.environ["SHAREDWORLD_TEST_PYTHON"] = str(ROOT / "scripts/rust-server.sh")
    return build_for_tests() and mod_checks.library() and old_mods.main()


def pi() -> bool:
    # Zig has a C compiler and libraries for other machines, for SQLite.
    tools = CRATE / "target/pi-tools"
    if not (tools / "bin/cargo-zigbuild").exists():
        if not (run(sys.executable, "-m", "venv", tools)
                and run(tools / "bin/pip", "install", "-q", "cargo-zigbuild==0.25.1", "ziglang==0.17.1")):
            return False
    path = f"{tools / 'bin'}{os.pathsep}{os.environ['PATH']}"
    out = CRATE / "target/pi"
    out.mkdir(parents=True, exist_ok=True)
    for target, name in PI.items():
        if not (run("rustup", "target", "add", target)
                and run("cargo", "zigbuild", "--locked", "--release", "--target", target, PATH=path)):
            return False
        built = out / f"shared-world-server-{name}"
        shutil.copy(CRATE / "target" / target / "release/shared-world-server", built)
        print(f"{built} ({built.stat().st_size / 1e6:.1f} MB)")
    return True


if __name__ == "__main__":
    checks = {"server": server, "library": library, "pi": pi}
    if len(sys.argv) != 2 or sys.argv[1] not in checks:
        sys.exit(__doc__)
    sys.exit(0 if checks[sys.argv[1]]() else 1)
