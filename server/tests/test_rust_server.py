"""What only the Rust server needs tests for. See rust_server.py."""
from __future__ import annotations

import argparse
import contextlib
import hashlib
import http.client
import os
import re
import shutil
import sqlite3
import subprocess
from pathlib import Path

import pytest

from interleave import Player, damage
from rust_server import BINARY, PYTHON, RustServer

pytestmark = pytest.mark.skipif(not BINARY, reason="needs SHARED_WORLD_SERVER_BIN")

BUILD = {"region": b"a build", "level": b"level data"}


def _register(server, user, admin=False):
    """A user whose token is their own name."""
    server.get_db().execute(
        "INSERT INTO users (user_id, display_name, auth_secret_hash, is_admin, created_at) "
        "VALUES (?, ?, ?, ?, 0)", (user, user.title(), server.hash_secret(user), admin))


# ----- the same as the Python server -----

def test_it_answers_the_same_addresses(server):
    def shape(rules):
        return {(method, re.sub("<[^>]+>", "{}", r.rule), r.endpoint)
                for r in rules for method in r.methods - {"HEAD", "OPTIONS"}}
    assert shape(server.routes()) == shape(server.python().app.url_map.iter_rules())


def test_the_python_server_accepts_its_cookies(server, client):
    _register(server, "ann", admin=True)
    client.post("/admin/login", data={"user_id": "ann", "token": "ann"})
    cookie = client.get_cookie("admin_auth").value
    python = server.python()
    assert python._verify_admin_auth(cookie) == "ann"
    signed, _, mac = cookie.rpartition(".")
    for bad, status in ((cookie, 200), ("", 302), (signed, 302), (f"{signed}.", 302),
                        (f"{signed}.{mac[:-2]}", 302), ("v2" + cookie[2:], 302),
                        (python._sign_admin_auth("nobody"), 403)):
        for app in (server.app, python.app):
            other = app.test_client()
            other.set_cookie("admin_auth", bad)
            assert other.get("/admin/").status_code == status, bad


def test_expired_cookies_are_refused(server, client, monkeypatch):
    _register(server, "ann", admin=True)
    client.post("/admin/login", data={"user_id": "ann", "token": "ann"})
    assert client.get("/admin/").status_code == 200
    now = server.now_seconds() + server.python().ADMIN_SESSION_TTL + 1
    monkeypatch.setattr(server, "now_seconds", lambda: now)
    assert client.get("/admin/").status_code == 302


def test_either_server_can_take_over_the_data(tmp_path, monkeypatch):
    """Save on one, then the other, in turn, and move a backup between them."""
    data = tmp_path / "data"
    monkeypatch.setenv("SHARED_WORLD_DATA", str(data))
    servers = [RustServer(data, PYTHON), RustServer(data)]
    world = None
    for base in range(6):
        server = servers[base % 2]
        ann = Player(server, "ann")
        world = world or ann.create_world()
        assert ann.acquire(world) == 200
        assert ann.save(world, {**BUILD, "region": b"build %d" % base}, base) == 200
        status = ann.http.get(f"/api/worlds/{world}/status").get_json()
        assert (status["state"], status["current_version"]) == ("AVAILABLE", base + 1)
        assert damage(server) == []
        server.stop()

    for i in range(2):
        copy = tmp_path / f"backup-{i}"
        assert servers[i]._cli_backup(argparse.Namespace(dest=str(copy), force=False)) == 0
        assert damage(server, copy) == []
        assert servers[1 - i]._cli_restore(argparse.Namespace(source=str(copy), force=True)) == 0
        assert damage(server) == []


ADDED_SINCE = {
    "worlds": ["lease_unconfirmed", "lease_requested_at", "recovery_owner_account", "recovery_owner_display",
               "recovery_started_at", "dirty_max_seconds", "dirty_expires_at", "checkpoint_manifest_hash",
               "checkpoint_at", "checkpoint_by", "mod_set_hash", "mod_set_json", "lease_needs_json"],
    "users": ["last_used_at", "mod_api"],
    "world_versions": ["pinned", "needs_json"],
}


@pytest.mark.parametrize("old", [False, True], ids=["new", "from an old version"])
def test_it_makes_the_same_database(tmp_path, monkeypatch, old):
    found = []
    for name, program in (("python", PYTHON), ("rust", [BINARY])):
        data = tmp_path / name
        monkeypatch.setenv("SHARED_WORLD_DATA", str(data))
        server = RustServer(data, program)
        server.start()
        if old:
            server.stop()
            with contextlib.closing(sqlite3.connect(server._database, isolation_level=None)) as db:
                for table, columns in ADDED_SINCE.items():
                    for column in columns:
                        db.execute(f"ALTER TABLE {table} DROP COLUMN {column}")
                db.execute("CREATE TABLE manifest_objects (a)")
            server.start()
        server.stop()
        with contextlib.closing(sqlite3.connect(server._database)) as db:
            tables = db.execute("SELECT type, name, tbl_name FROM sqlite_master ORDER BY 1, 2").fetchall()
            found.append((tables, {t[1]: db.execute(f"PRAGMA table_info({t[1]})").fetchall() for t in tables}))
    assert found[1] == found[0]


# ----- disk full, crashes and power cuts -----

def test_a_full_disk(server, tmp_path):
    """On a real disk of 2 MB. It says why uploads fail, and goes on answering."""
    data = tmp_path / "small"
    data.mkdir()
    inside = f'mount -t tmpfs -o size=2m small "{data}" && exec "$@"'
    server._run_with = ["unshare", "--user", "--map-root-user", "--mount", "sh", "-c", inside, "sh"]
    if subprocess.run([*server._run_with, "true"], capture_output=True).returncode:
        pytest.skip("this system doesn't let users mount a disk")
    server._settings["SHARED_WORLD_DATA"] = str(data)
    ann = Player(server, "ann")
    world = ann.create_world()
    assert ann.acquire(world) == 200
    refused = renewed = 0
    for i in range(300):
        body = os.urandom(20_000)
        r = ann.http.put(f"/api/objects/{hashlib.sha256(body).hexdigest()}", data=body)
        assert r.status_code in (200, 507), r.data
        if r.status_code == 507:
            refused += 1
            assert "disk is full" in r.get_json()["message"]
            # There is often, but not always, room for this.
            r = ann.http.post(f"/api/worlds/{world}/lease/renew", json={"lease_token": ann.token})
            assert r.status_code in (200, 507), r.data
            renewed += r.status_code == 200
    assert refused > 100 and renewed > 0
    assert ann.http.get(f"/api/worlds/{world}/status").get_json()["state"] == "LEASED"


@pytest.fixture(scope="module")
def stop_at(tmp_path_factory):
    library = tmp_path_factory.mktemp("stop") / "stop_at.so"
    if not shutil.which("cc") or os.name != "posix":
        pytest.skip("needs a C compiler")
    source = Path(__file__).with_name("stop_at.c")
    subprocess.run(["cc", "-shared", "-fPIC", "-Wall", "-o", library, source, "-ldl"], check=True)
    return library


@pytest.mark.parametrize("power_cut", [False, True], ids=["killed", "power cut"])
def test_a_save_survives_a_crash_at_any_step(tmp_path, monkeypatch, stop_at, power_cut):
    """A power cut also empties every file that wasn't flushed to disk yet."""
    step, finished = 0, False
    while not finished:
        folder = tmp_path / str(step)
        armed, log = folder / "armed", folder / "log"
        (folder / "data").mkdir(parents=True)
        monkeypatch.setenv("SHARED_WORLD_DATA", str(folder / "data"))
        server = RustServer(folder / "data")
        server._settings = {"LD_PRELOAD": str(stop_at), "STOP_ARMED": str(armed),
                            "STOP_LOG": str(log), "STOP_AT": str(step),
                            "SHARED_WORLD_SAFE_WRITES": "1"}
        ann = Player(server, "ann")
        world = ann.create_world()
        ann.acquire(world)
        assert ann.save(world, {"region": b"first"}) == 200
        ann.acquire(world)
        armed.touch()
        status = None
        with contextlib.suppress(http.client.HTTPException, OSError):
            status = ann.save(world, BUILD, base=1)
        # Cleanup and SQLite's own work after the answer are not waited for.
        finished = server._process.poll() is None and status is not None
        if finished:
            server._process.kill()
        server.stop()
        if power_cut:
            unflushed = set()
            log.touch()
            for what, _, path in (line.partition(" ") for line in log.read_text().splitlines()):
                if what == "sync":
                    unflushed.clear()
                elif what == "rename":
                    unflushed.add(path)
            for path in unflushed:
                Path(path).write_bytes(b"")

        server._settings = {}
        server.start()
        where = f"stopped at step {step}, status {status}"
        try:
            assert damage(server) == [], where
            version = ann.http.get(f"/api/worlds/{world}/status").get_json()["current_version"]
            if status is not None:
                assert (status, version) == (200, 2), where
            if version == 1:
                ann.acquire(world)
                assert ann.save(world, BUILD, base=1) == 200, where
                assert damage(server) == [], where
        finally:
            server.stop()
        shutil.rmtree(folder)
        step += 1
    assert step > 10


def test_cleanup_deletes_nothing_when_it_cannot_read_a_manifest(server):
    ann = Player(server, "ann")
    world = ann.create_world()
    ann.acquire(world)
    assert ann.save(world, BUILD) == 200
    (manifest,) = server.MANIFESTS_DIR.rglob("*.json")
    hidden = manifest.with_suffix(".hidden")
    manifest.rename(hidden)
    server._invalidate_object_hashes_cache()
    assert server.request("POST", "/_test/gc?window=-1").status_code == 500
    hidden.rename(manifest)
    assert damage(server) == []
    server._gc_objects_and_manifests(None, safety_window_seconds=-1)  # the failure isn't remembered
    assert damage(server) == []
