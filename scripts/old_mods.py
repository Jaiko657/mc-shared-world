#!/usr/bin/env python3
"""Check that older releases of the mod still work with this server.

    python scripts/old_mods.py              run the check
    python scripts/old_mods.py add v2.1.0   keep another release, from its tag

Runs the sync library and integration tests that each release in
scripts/old-mods came out with, against the server in this checkout.
"""
from __future__ import annotations

import io
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OLD_MODS = ROOT / "scripts" / "old-mods"
LIBRARY = "mod/shared-world-core"


def add(tag: str) -> None:
    kept = OLD_MODS / tag
    kept.mkdir()
    archive = subprocess.run(["git", "archive", f"{tag}:{LIBRARY}"], cwd=ROOT,
                             check=True, capture_output=True).stdout
    with tarfile.open(fileobj=io.BytesIO(archive)) as tar:
        tar.extractall(kept, filter="data")
    # The library's own tests don't use the server.
    tests = kept / "src/test/java/com/sharedworld/core"
    for test in [*tests.glob("*Test.java"), *tests.glob("TwoPlayersIT.java")]:
        test.unlink()


def run(release: str, work: Path) -> bool:
    # The tests look for the server two folders up.
    folder = work / release
    mod = folder / "mod"
    shutil.copytree(ROOT / "server", folder / "server",
                    ignore=shutil.ignore_patterns(".*", "__pycache__", "data", "tests"))
    shutil.copytree(OLD_MODS / release, folder / LIBRARY)
    shutil.copytree(ROOT / "mod/gradle", mod / "gradle")
    for name in ("gradlew", "gradlew.bat", "gradle.properties"):
        shutil.copy(ROOT / "mod" / name, mod)
    (mod / "settings.gradle").write_text("include 'shared-world-core'\n")
    # These tests mostly wait for leases to run out, so run them side by side.
    (mod / "parallel.gradle").write_text(
        "allprojects { tasks.withType(Test).configureEach { maxParallelForks = 4 } }\n")
    script = mod / ("gradlew.bat" if os.name == "nt" else "gradlew")
    # Gradle doesn't know that the result depends on the server, and without
    # --rerun would reuse one from before the server changed.
    done = subprocess.run(
        [str(script), ":shared-world-core:test", "--rerun", "--tests", "*integration*",
         "--init-script", "parallel.gradle", "--max-workers", "4", "--console=plain"],
        cwd=mod, env={"SHAREDWORLD_TEST_PYTHON": sys.executable, **os.environ},
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
        encoding="utf-8", errors="replace")
    works = done.returncode == 0
    print(done.stdout, end="")
    print(f"== The mod from {release} {'works' if works else 'DOES NOT WORK'} with this server",
          flush=True)
    return works


def main() -> bool:
    releases = sorted(path.name for path in OLD_MODS.iterdir() if path.is_dir())
    if not releases:
        sys.exit(f"{OLD_MODS} is empty")
    with (tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as work,
          ThreadPoolExecutor(len(releases)) as pool):
        return all(list(pool.map(lambda release: run(release, Path(work)), releases)))


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "add":
        add(sys.argv[2])
    elif len(sys.argv) == 1:
        sys.exit(0 if main() else 1)
    else:
        sys.exit(__doc__)
