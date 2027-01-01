#!/usr/bin/env python3
"""The checks in .github/checks.toml that need more than one command.

    library           test the sync library
    jars              build the mod for every target in mod/targets.json
    server-package    package the server, unpack it, and start it
"""
from __future__ import annotations

import os
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

import release

ROOT = Path(__file__).resolve().parent.parent
MOD = ROOT / "mod"


def gradle(*args: str) -> bool:
    script = MOD / ("gradlew.bat" if os.name == "nt" else "gradlew")
    # On demand, so that only the Minecraft versions being built are downloaded.
    return subprocess.run([str(script), *args, "--configure-on-demand",
                           "--console=plain"], cwd=MOD).returncode == 0


def library() -> bool:
    # Gradle would otherwise skip tests that passed before, without noticing
    # that the server they play against has changed.
    return gradle(":shared-world-core:cleanTest", ":shared-world-core:test",
                  "--no-build-cache")


def jars() -> bool:
    targets = release.load_targets(ROOT)
    builds = [f":{target['module']}:build" for target in targets]
    # Forge's download site sometimes answers "not found" for files it has.
    # A dry run downloads them without building anything, so only that is tried
    # again. Gradle remembers "not found", so that has to be forgotten first.
    # If it never works, the build below says why.
    home = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
    for wait in (20, 60, 120, 0):
        if gradle(*builds, "--dry-run"):
            break
        gradle("--stop")
        for metadata in home.glob("caches/modules-2/metadata-*"):
            shutil.rmtree(metadata, ignore_errors=True)
        time.sleep(wait)
    shutil.rmtree(MOD / "build/jars", ignore_errors=True)
    if not gradle(*builds):
        return False
    version = release.check(ROOT)
    names = [f"sharedworld-{version}-{target['loader']}-{target['minecraft']}.jar"
             for target in targets]
    missing = [name for name in names if not (MOD / "build/jars" / name).is_file()]
    if missing:
        print("The build didn't make " + ", ".join(missing), file=sys.stderr)
    return not missing


def server_package() -> bool:
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as temp:
        package = release.package_server(ROOT, Path(temp))
        zipfile.ZipFile(package).extractall(temp)
        folder = Path(temp) / package.stem
        with socket.socket() as free:
            free.bind(("127.0.0.1", 0))
            port = free.getsockname()[1]
        subprocess.run([sys.executable, "sync_server.py", "tune"], cwd=folder, check=True)
        server = subprocess.Popen([sys.executable, "sync_server.py", "serve",
                                   "--port", str(port)], cwd=folder)
        try:
            for page in ("api/health", "admin/login", "static/htmx.min.js"):
                fetch(f"http://127.0.0.1:{port}/{page}")
        finally:
            server.terminate()
            server.wait(10)
    return True


def fetch(url: str) -> None:
    direct = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    for attempt in range(30):
        try:
            with direct.open(url, timeout=10):
                print(f"{url} works")
                return
        except urllib.error.HTTPError:
            raise
        except OSError:
            if attempt == 29:
                raise
            time.sleep(0.5)


if __name__ == "__main__":
    checks = {"library": library, "jars": jars, "server-package": server_package}
    if len(sys.argv) != 2 or sys.argv[1] not in checks:
        sys.exit(__doc__)
    sys.exit(0 if checks[sys.argv[1]]() else 1)
