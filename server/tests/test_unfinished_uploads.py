"""What the server keeps, and doesn't, when an upload never finishes."""
from __future__ import annotations

import hashlib
import sqlite3
import struct

import pytest


def _frame(body: bytes) -> bytes:
    return hashlib.sha256(body).digest() + struct.pack(">Q", len(body)) + body


def _gc(server, window):
    db = sqlite3.connect(server.DB_PATH, isolation_level=None)
    db.row_factory = sqlite3.Row
    server._delete_abandoned_shares(db)
    return server._gc_objects_and_manifests(db, safety_window_seconds=window)


def _acquire(client, world, version=0):
    return client.post(f"/api/worlds/{world}/lease/acquire",
                       json={"account": "matt", "display_name": "Matt",
                             "base_version": version}).get_json()["lease_token"]


def _exists(client, world):
    return client.get(f"/api/worlds/{world}/status").status_code == 200


def test_objects_of_a_cut_off_batch_can_be_cleaned_up(client, server):
    arrived = b"arrived whole"
    r = client.post("/api/objects/_batch", data=_frame(arrived) + _frame(b"cut off")[:-3])
    assert r.status_code == 400
    h = hashlib.sha256(arrived).hexdigest()
    path = server._object_path(h)
    assert path.exists()
    # The retry doesn't need to send it again...
    assert client.post("/api/objects/missing", json={"hashes": [h]}).get_json()["missing"] == []
    # ...and without one, cleanup finds it.
    assert _gc(server, -1)["removed_objects"] == 1
    assert not path.exists()


def test_oversized_file_gets_a_clear_answer(client, server, monkeypatch):
    monkeypatch.setattr(server, "MAX_OBJECT_BYTES", 2 * 1024 * 1024)
    body = b"x" * (2 * 1024 * 1024 + 1)
    r = client.put(f"/api/objects/{hashlib.sha256(body).hexdigest()}", data=body)
    assert r.status_code == 413
    assert "up to 2 MB" in r.get_json()["message"]
    assert not list(server.OBJECTS_DIR.rglob("*.tmp.*"))


def test_cancelled_share_deletes_the_empty_world(client, world):
    token = _acquire(client, world)
    assert client.post(f"/api/worlds/{world}/lease/release",
                       json={"lease_token": "wrong", "delete_if_empty": True}).status_code == 409
    assert _exists(client, world)
    r = client.post(f"/api/worlds/{world}/lease/release",
                    json={"lease_token": token, "delete_if_empty": True})
    assert r.status_code == 200
    assert not _exists(client, world)


def test_a_world_with_a_version_is_never_deleted(client, server, world):
    raw = b'{"format":1,"entries":[]}'
    mh = client.post("/api/manifests", data=raw).get_json()["hash"]
    token = _acquire(client, world)
    assert client.post(f"/api/worlds/{world}/commit", json={
        "lease_token": token, "base_version": 0, "manifest_hash": mh}).status_code == 200
    token = _acquire(client, world, 1)
    r = client.post(f"/api/worlds/{world}/lease/release",
                    json={"lease_token": token, "delete_if_empty": True})
    assert r.status_code == 200
    with sqlite3.connect(server.DB_PATH) as db:
        db.execute("UPDATE worlds SET updated_at = 0")
    _gc(server, 3600)
    assert client.get(f"/api/worlds/{world}/status").get_json()["state"] == "AVAILABLE"


@pytest.mark.parametrize("age_days, kept", [(6, True), (8, False)])
def test_old_empty_worlds_are_cleaned_up(client, server, world, age_days, kept):
    with sqlite3.connect(server.DB_PATH) as db:
        db.execute("UPDATE worlds SET updated_at = updated_at - ?", (age_days * 86400,))
    _gc(server, 3600)
    assert _exists(client, world) is kept


def test_an_old_empty_world_is_kept_only_while_it_is_being_shared(client, server, world):
    _acquire(client, world)
    with sqlite3.connect(server.DB_PATH) as db:
        db.execute("UPDATE worlds SET updated_at = 0")
    _gc(server, 3600)
    assert _exists(client, world)
    # The game crashed, so nobody ended the lease.
    with sqlite3.connect(server.DB_PATH) as db:
        db.execute("UPDATE worlds SET updated_at = 0, lease_expires_at = 1")
    _gc(server, 3600)
    assert not _exists(client, world)
