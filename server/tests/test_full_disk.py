"""A server with no space left says so, and keeps serving what it has."""
from __future__ import annotations

import builtins
import errno
import hashlib
import sqlite3

import pytest

from rust_server import BINARY


def _no_space(*_args, **_kwargs):
    raise OSError(errno.ENOSPC, "No space left on device")


@pytest.fixture
def full_disk(server, monkeypatch):
    if BINARY:
        pytest.skip("test_rust_server.py fills a real disk")
    real_open = builtins.open

    def open_(path, mode="r", *args, **kwargs):
        if "w" in mode and ".tmp." in str(path):
            _no_space()
        return real_open(path, mode, *args, **kwargs)

    monkeypatch.setattr(builtins, "open", open_)


def test_upload_to_a_full_disk_says_why(client, full_disk):
    body = b"x" * 1000
    h = hashlib.sha256(body).hexdigest()
    r = client.put(f"/api/objects/{h}", data=body)
    assert r.status_code == 507
    assert "disk is full" in r.get_json()["message"]
    assert client.post("/api/objects/missing", json={"hashes": [h]}).get_json()["missing"] == [h]


@pytest.mark.parametrize("error, full", [
    (sqlite3.OperationalError("database or disk is full"), True),
    (sqlite3.OperationalError("database is locked"), False),
    (OSError(errno.EACCES, "Permission denied"), False),
])
def test_which_errors_mean_a_full_disk(server, error, full):
    assert server._is_disk_full(error) is full


def test_disk_io_error_means_full_only_without_space(server, monkeypatch):
    error = sqlite3.OperationalError("disk I/O error")
    assert not server._is_disk_full(error)
    usage = server.shutil.disk_usage(server.DATA_DIR)._replace(free=0)
    monkeypatch.setattr(server.shutil, "disk_usage", lambda _path: usage)
    assert server._is_disk_full(error)


def test_unknown_token_is_not_mistaken_for_a_missing_invite(client, server):
    db = sqlite3.connect(server.DB_PATH)
    db.execute("INSERT INTO users (user_id, display_name, auth_secret_hash, created_at) "
               "VALUES ('bob', 'Bob', ?, 0)", (server.hash_secret("right"),))
    db.commit()
    db.close()
    assert client.get("/api/worlds", headers={"Authorization": "Bearer wrong"}).status_code == 401
    assert client.get("/api/worlds", headers={"Authorization": "Bearer right"}).status_code == 200


def test_database_side_files_outlive_requests(client, server, world):
    shm = server.DB_PATH.with_name(server.DB_PATH.name + "-shm")
    assert BINARY or not shm.exists()
    held = server._hold_database_open()
    try:
        assert client.get(f"/api/worlds/{world}/status").status_code == 200
        assert shm.exists()
    finally:
        held.close()


def test_full_disk_is_recognised_behind_a_failed_rollback(server):
    try:
        try:
            raise sqlite3.OperationalError("database or disk is full")
        except sqlite3.Error:
            raise sqlite3.OperationalError("cannot rollback - no transaction is active")
    except sqlite3.Error as e:
        assert server._is_disk_full(e)
