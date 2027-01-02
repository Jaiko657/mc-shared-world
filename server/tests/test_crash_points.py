"""Stopping the server at every step of a save, and failed disk reads."""
from __future__ import annotations

import json
import os
import shutil
import signal
import sqlite3
import subprocess
import sys
from pathlib import Path

import pytest

from interleave import Explorer, Player, damage
from rust_server import COMMAND

BUILD = {"region": b"a build", "level": b"level data"}


@pytest.fixture
def explorer(server, tmp_path, monkeypatch):
    return Explorer(server, tmp_path, monkeypatch)


def _save_and_die(explorer, player, world, step) -> dict:
    """Save in a child process that stops dead just before ``step``."""
    read_end, write_end = os.pipe()
    pid = os.fork()
    if pid == 0:
        signal.alarm(30)  # never leave the parent waiting
        steps, unflushed = [], []
        replace = os.replace

        def report(**result):
            os.write(write_end, json.dumps({"unflushed": unflushed, **result}).encode())
            os._exit(0)

        def before_step(label):
            if len(steps) == step:
                report(stopped_before=label)
            steps.append(label)

        def record_replace(src, dest):
            replace(src, dest)
            unflushed.append(str(dest))

        def sync():
            explorer.before_step("flush to disk")
            unflushed.clear()
        try:
            os.replace, os.sync = record_replace, sync
            explorer.before_step = before_step
            report(status=player.save(world, BUILD, base=1))
        finally:
            os._exit(1)
    os.close(write_end)
    with os.fdopen(read_end, "rb") as f:
        result = f.read()
    os.waitpid(pid, 0)
    return json.loads(result)


@pytest.mark.skipif(not hasattr(os, "fork"), reason="needs fork")
@pytest.mark.parametrize("power_cut", [False, True], ids=["killed", "power cut"])
def test_a_save_survives_a_crash_at_any_step(explorer, server, power_cut):
    """A power cut also empties every file that wasn't flushed to disk yet."""
    assert server.TUNING.safe_writes
    step, finished = 0, False
    while not finished:
        data = explorer.fresh_server()
        ann = Player(server, "ann")
        world = ann.create_world()
        ann.acquire(world)
        assert ann.save(world, {"region": b"first"}) == 200
        ann.acquire(world)

        result = _save_and_die(explorer, ann, world, step)
        finished = "status" in result
        if power_cut:
            for path in result["unflushed"]:
                Path(path).write_bytes(b"")
        explorer.forget()
        server.startup_recovery()

        where = f"stopped at step {step}: {result}"
        assert damage(server) == [], where
        version = ann.http.get(f"/api/worlds/{world}/status").get_json()["current_version"]
        if finished:
            assert (result["status"], version) == (200, 2), where
        if version == 1:
            ann.acquire(world)
            assert ann.save(world, BUILD, base=1) == 200, where
            assert damage(server) == [], where
        shutil.rmtree(data)
        step += 1
    assert step > 20


def _gc(server):
    db = sqlite3.connect(server.DB_PATH, isolation_level=None)
    return server._gc_objects_and_manifests(db, safety_window_seconds=-1)


def _published(server):
    ann = Player(server, "ann")
    world = ann.create_world()
    ann.acquire(world)
    assert ann.save(world, BUILD) == 200
    server._MANIFEST_HASHES_CACHE.clear()  # as after a restart
    return ann, world


def test_gc_deletes_nothing_when_it_cannot_read_a_manifest(server, monkeypatch):
    _published(server)
    read = Path.read_bytes

    def failing(path):
        if path.suffix == ".json":
            raise OSError(24, "Too many open files")
        return read(path)
    with monkeypatch.context() as m:
        m.setattr(Path, "read_bytes", failing)
        with pytest.raises(server.ManifestUnreadable):
            _gc(server)
    assert server._gc_status_snapshot()["state"] == "error"
    assert damage(server) == []
    _gc(server)  # and the failure isn't remembered
    assert damage(server) == []


def test_saving_again_repairs_a_damaged_manifest(server):
    ann, world = _published(server)
    (path,) = server.MANIFESTS_DIR.rglob("*.json")
    path.write_bytes(b"")
    with pytest.raises(server.ManifestUnreadable):
        _gc(server)
    ann.upload(BUILD)
    assert damage(server) == []


def test_gc_objects_command_refuses_while_the_server_runs(server, tmp_path):
    env = {**os.environ, "SHARED_WORLD_DATA": str(tmp_path)}
    command = [*COMMAND, "gc-objects"]

    def run():
        return subprocess.run(command, env=env, capture_output=True, text=True, timeout=60)
    lock = server._lock_data_dir()
    refused = run()
    assert refused.returncode == 1
    assert "server is running" in refused.stderr
    lock.close()
    assert run().returncode == 0
