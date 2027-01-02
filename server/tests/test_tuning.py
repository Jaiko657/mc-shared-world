"""Hardware profiles, and the server staying correct with several threads."""
from __future__ import annotations

import hashlib
import json
import os
import socket
import struct
import subprocess
import sys
import threading
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import pytest

SERVER_DIR = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(SERVER_DIR))
import tuning  # noqa: E402
from rust_server import COMMAND  # noqa: E402

OLD = 7 * 24 * 3600


def _sha(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def _manifest(files: dict[str, bytes]) -> bytes:
    return json.dumps({"format": 1, "entries": [
        {"path": p, "hash": _sha(b), "size": len(b)} for p, b in sorted(files.items())
    ]}, separators=(",", ":")).encode()


def _upload(client, files) -> str:
    frames = b"".join(hashlib.sha256(b).digest() + struct.pack(">Q", len(b)) + b
                      for b in files.values())
    assert client.post("/api/objects/_batch", data=frames).status_code == 200
    r = client.post("/api/manifests", data=_manifest(files))
    assert r.status_code == 200, r.get_data(as_text=True)
    return r.get_json()["hash"]


def _lease(client, world, base=0) -> str:
    return client.post(f"/api/worlds/{world}/lease/acquire", json={
        "account": "a", "display_name": "A", "base_version": base}).get_json()["lease_token"]


def _age_everything(server):
    """Make every stored object and manifest look a week old."""
    import sqlite3
    with sqlite3.connect(server.DB_PATH) as db:
        db.execute("UPDATE storage_objects SET created_at = created_at - ?", (OLD,))
        db.execute("UPDATE manifests SET created_at = created_at - ?", (OLD,))


def _gc(server):
    with server.app.app_context():
        return server._gc_objects_and_manifests(server.get_db())


# ----- choosing settings -----

@pytest.mark.parametrize("machine,memory,expected", [
    ("armv6l", 512 * 2**20, "small"),
    ("aarch64", 460 * 2**20, "small"),
    ("x86_64", 900 * 2**20, "standard"),
    ("aarch64", 8 * 2**30, "standard"),
    ("AMD64", None, "standard"),
])
def test_auto_profile(monkeypatch, machine, memory, expected):
    monkeypatch.setattr(tuning.platform, "machine", lambda: machine)
    monkeypatch.setattr(tuning, "memory_bytes", lambda: memory)
    assert tuning.load({}).profile == expected


def test_settings_override_the_profile():
    t = tuning.load({"SHARED_WORLD_PROFILE": "small", "SHARED_WORLD_SAFE_WRITES": "1"})
    assert (t.threads, t.parallel_transfers, t.safe_writes) == (1, 1, True)


@pytest.mark.parametrize("env", [
    {"SHARED_WORLD_PROFILE": "turbo"},
    {"SHARED_WORLD_THREADS": "0"},
    {"SHARED_WORLD_THREADS": "lots"},
    {"SHARED_WORLD_SAFE_WRITES": "2"},
])
def test_bad_settings_are_refused_by_name(env):
    with pytest.raises(SystemExit, match=next(iter(env))):
        tuning.load(env)


def test_health_tells_the_mod_how_many_transfers(client, server):
    assert client.get("/api/health").get_json()["parallel_transfers"] \
        == server.TUNING.parallel_transfers


# ----- cleanup -----

def test_gc_keeps_checkpoints(client, server, world):
    token = _lease(client, world)
    mh = _upload(client, {"level.dat": b"autosave"})
    assert client.post(f"/api/worlds/{world}/checkpoint", json={
        "lease_token": token, "base_version": 0, "manifest_hash": mh}).status_code == 200
    _age_everything(server)
    assert _gc(server)["removed_objects"] == 0
    assert client.get(f"/api/objects/{_sha(b'autosave')}").status_code == 200
    assert client.get(f"/api/manifests/{mh}").status_code == 200


def test_gc_leaves_a_slow_upload_alone(client, server):
    client.put(f"/api/objects/{_sha(b'slow')}", data=b"slow")
    import sqlite3
    with sqlite3.connect(server.DB_PATH) as db:
        db.execute("UPDATE storage_objects SET created_at = created_at - 7200")
    assert _gc(server)["removed_objects"] == 0
    _age_everything(server)
    assert _gc(server)["removed_objects"] == 1


def test_gc_spares_what_came_back_into_use_during_the_sweep(client, server, world, monkeypatch):
    """A save that reuses old leftovers, landing between GC's two phases."""
    files = {"level.dat": b"leftover"}
    mh = _upload(client, files)
    _age_everything(server)
    token = _lease(client, world)
    real_sweep = server._gc_sweep_batched

    def commit_first(*args, **kwargs):
        monkeypatch.setattr(server, "_gc_sweep_batched", real_sweep)
        with server.app.test_client() as other:
            assert other.post("/api/manifests", data=_manifest(files)).status_code == 200
            assert other.post(f"/api/worlds/{world}/commit", json={
                "lease_token": token, "base_version": 0,
                "manifest_hash": mh}).status_code == 200
        return real_sweep(*args, **kwargs)

    monkeypatch.setattr(server, "_gc_sweep_batched", commit_first)
    result = _gc(server)
    assert (result["removed_manifests"], result["removed_objects"]) == (0, 0)
    assert client.get(f"/api/objects/{_sha(b'leftover')}").status_code == 200


def test_reposting_a_manifest_checks_its_objects(client, server):
    files = {"level.dat": b"gone"}
    _upload(client, files)
    with server.app.app_context():
        server.get_db().execute("DELETE FROM storage_objects")
    server._invalidate_object_hashes_cache()
    assert client.post("/api/manifests", data=_manifest(files)).status_code == 409


def test_startup_drops_files_cut_short_by_a_power_cut(client, server):
    h = _sha(b"whole file")
    client.put(f"/api/objects/{h}", data=b"whole file")
    server._object_path(h).write_bytes(b"")
    server.startup_recovery()
    server._invalidate_object_hashes_cache()
    assert client.post("/api/objects/missing", json={"hashes": [h]}).get_json()["missing"] == [h]


# ----- the real server -----

@pytest.fixture
def live(tmp_path):
    """`serve` on an empty data folder, 8 threads."""
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    env = {**os.environ, "SHARED_WORLD_DATA": str(tmp_path / "data"),
           "SHARED_WORLD_PROFILE": "standard", "SHARED_WORLD_GC_SAFETY_SECONDS": "3600"}
    proc = subprocess.Popen(
        [*COMMAND, "serve", "--port", str(port)],
        cwd=SERVER_DIR, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def call(path, body=None, headers=None):
        data = body if body is None or isinstance(body, bytes) else json.dumps(body).encode()
        req = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data=data,
                                     headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=60) as r:
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read())

    try:
        for _ in range(100):
            try:
                if call("/api/health")[0] == 200:
                    break
            except OSError:
                time.sleep(0.1)
        yield call
    finally:
        proc.terminate()
        proc.wait(10)


def test_serve_works_on_an_empty_folder(live):
    status, body = live("/api/worlds")
    assert (status, body) == (200, {"worlds": []})


def test_only_one_player_wins_a_lease_race(live):
    for _ in range(10):
        world = live("/api/worlds", {"display_name": "race"})[1]["world_id"]
        barrier = threading.Barrier(8)

        def acquire(i):
            barrier.wait()
            return live(f"/api/worlds/{world}/lease/acquire",
                        {"account": f"p{i}", "display_name": f"P{i}", "base_version": 0})[0]

        with ThreadPoolExecutor(8) as pool:
            codes = sorted(pool.map(acquire, range(8)))
        assert codes == [200] + [409] * 7


def test_only_one_of_many_simultaneous_commits_lands(live):
    blob = b"x"
    live("/api/objects/_batch", hashlib.sha256(blob).digest() + struct.pack(">Q", 1) + blob)
    mh = live("/api/manifests", _manifest({"level.dat": blob}))[1]["hash"]
    for _ in range(10):
        world = live("/api/worlds", {"display_name": "race"})[1]["world_id"]
        token = live(f"/api/worlds/{world}/lease/acquire",
                     {"account": "a", "display_name": "A", "base_version": 0})[1]["lease_token"]
        barrier = threading.Barrier(8)

        def commit(_):
            barrier.wait()
            return live(f"/api/worlds/{world}/commit", {
                "lease_token": token, "base_version": 0, "manifest_hash": mh})[0]

        with ThreadPoolExecutor(8) as pool:
            codes = sorted(pool.map(commit, range(8)))
        assert codes == [200] + [409] * 7
        assert len(live(f"/api/worlds/{world}/versions")[1]["versions"]) == 1


def test_many_players_saving_at_once(live):
    """Eight players share some blocks and save repeatedly while GC runs
    after every commit. Every saved version must stay complete."""
    shared = [os.urandom(3000) for _ in range(20)]

    def play(player):
        world = live("/api/worlds", {"display_name": f"w{player}"})[1]["world_id"]
        last = None
        for version in range(5):
            files = {f"s{i:02}": b for i, b in enumerate(shared)}
            files |= {f"t{i:02}": os.urandom(3000) for i in range(20)}
            token = live(f"/api/worlds/{world}/lease/acquire", {
                "account": f"p{player}", "display_name": "P", "base_version": version})[1]["lease_token"]
            body = b"".join(hashlib.sha256(b).digest() + struct.pack(">Q", len(b)) + b
                            for b in files.values())
            assert live("/api/objects/_batch", body)[0] == 200
            status, m = live("/api/manifests", _manifest(files))
            assert status == 200, m
            status, r = live(f"/api/worlds/{world}/commit", {
                "lease_token": token, "base_version": version, "manifest_hash": m["hash"]})
            assert status == 200, r
            last = [_sha(b) for b in files.values()]
        return last

    with ThreadPoolExecutor(8) as pool:
        hashes = [h for hs in pool.map(play, range(8)) for h in hs]
    assert live("/api/objects/missing", {"hashes": hashes}) == (200, {"missing": []})
