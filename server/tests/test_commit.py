"""commit endpoint: invariants and lease/version interactions."""
from __future__ import annotations

import hashlib
import json


def _sha256(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def _canonical_manifest(entries):
    items = sorted(entries, key=lambda e: e[0])
    payload = {"format": 1, "entries": [
        {"path": p, "hash": _sha256(body), "size": len(body)} for p, body in items
    ]}
    raw = json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    return raw, _sha256(raw)


def _put_object(client, body):
    h = _sha256(body)
    r = client.put(f"/api/objects/{h}", data=body)
    assert r.status_code == 200, r.get_data(as_text=True)
    return h


def _upload_manifest(client, files):
    for _, body in files:
        _put_object(client, body)
    raw, h = _canonical_manifest(files)
    r = client.post("/api/manifests", data=raw, content_type="application/json")
    assert r.status_code == 200, r.get_data(as_text=True)
    return h


def _acquire(client, world_id, base_version=0):
    r = client.post(f"/api/worlds/{world_id}/lease/acquire",
                    json={"account": "matt", "display_name": "Matt",
                          "base_version": base_version})
    assert r.status_code == 200, r.get_data(as_text=True)
    return r.get_json()


def test_commit_happy_path_bumps_version_and_clears_lease(client, world):
    mh = _upload_manifest(client, [("level.dat", b"level data"), ("region/r.0.0.mca", b"region data")])
    grant = _acquire(client, world)
    r = client.post(f"/api/worlds/{world}/commit", json={
        "lease_token": grant["lease_token"],
        "base_version": 0,
        "manifest_hash": mh,
    })
    assert r.status_code == 200, r.get_data(as_text=True)
    assert r.get_json() == {"new_version": 1, "manifest_hash": mh}

    # World is back to AVAILABLE with current_manifest_hash set.
    status = client.get(f"/api/worlds/{world}/status").get_json()
    assert status["state"] == "AVAILABLE"
    assert status["current_version"] == 1
    assert status["current_manifest_hash"] == mh


def test_commit_rejects_unstored_manifest(client, world):
    grant = _acquire(client, world)
    fake = "f" * 64
    r = client.post(f"/api/worlds/{world}/commit", json={
        "lease_token": grant["lease_token"],
        "base_version": 0,
        "manifest_hash": fake,
    })
    assert r.status_code == 409


def test_commit_rejects_stale_base_version(client, world):
    mh = _upload_manifest(client, [("a.dat", b"x")])
    grant = _acquire(client, world)
    r = client.post(f"/api/worlds/{world}/commit", json={
        "lease_token": grant["lease_token"],
        "base_version": 99,
        "manifest_hash": mh,
    })
    assert r.status_code == 409


def test_commit_rejects_wrong_lease_token(client, world):
    mh = _upload_manifest(client, [("a.dat", b"x")])
    _acquire(client, world)
    r = client.post(f"/api/worlds/{world}/commit", json={
        "lease_token": "wrong-token-completely",
        "base_version": 0,
        "manifest_hash": mh,
    })
    assert r.status_code == 409


def test_lease_acquire_returns_base_manifest_after_commit(client, world):
    mh = _upload_manifest(client, [("level.dat", b"hello")])
    grant = _acquire(client, world)
    client.post(f"/api/worlds/{world}/commit", json={
        "lease_token": grant["lease_token"],
        "base_version": 0,
        "manifest_hash": mh,
    })

    # A second acquire should see the hash in the response.
    grant2 = _acquire(client, world, base_version=1)
    assert grant2["base_manifest_hash"] == mh


def test_lease_acquire_returns_null_base_manifest_on_fresh_world(client, world):
    grant = _acquire(client, world)
    assert grant.get("base_manifest_hash") is None


def test_commit_two_versions_in_a_row(client, world):
    # v1
    mh1 = _upload_manifest(client, [("a.dat", b"first")])
    g1 = _acquire(client, world)
    r1 = client.post(f"/api/worlds/{world}/commit", json={
        "lease_token": g1["lease_token"], "base_version": 0, "manifest_hash": mh1,
    })
    assert r1.status_code == 200

    # v2 with a different manifest
    mh2 = _upload_manifest(client, [("a.dat", b"second")])
    assert mh1 != mh2
    g2 = _acquire(client, world, base_version=1)
    r2 = client.post(f"/api/worlds/{world}/commit", json={
        "lease_token": g2["lease_token"], "base_version": 1, "manifest_hash": mh2,
    })
    assert r2.status_code == 200
    assert r2.get_json()["new_version"] == 2


def test_object_dedup_across_commits(client, world, server):
    """Same content used by two versions stores one object on disk."""
    mh1 = _upload_manifest(client, [("a.dat", b"shared content")])
    g1 = _acquire(client, world)
    client.post(f"/api/worlds/{world}/commit", json={
        "lease_token": g1["lease_token"], "base_version": 0, "manifest_hash": mh1,
    })

    # Second version reuses the same blob under a new path.
    mh2 = _upload_manifest(client, [("b.dat", b"shared content")])
    g2 = _acquire(client, world, base_version=1)
    client.post(f"/api/worlds/{world}/commit", json={
        "lease_token": g2["lease_token"], "base_version": 1, "manifest_hash": mh2,
    })

    shared_hash = _sha256(b"shared content")
    # Exactly one row in storage_objects, one file on disk.
    rows = server.sqlite3.connect(server.DB_PATH).execute(
        "SELECT COUNT(*) FROM storage_objects WHERE sha256 = ?", (shared_hash,)
    ).fetchone()
    assert rows[0] == 1
    assert (server.OBJECTS_DIR / shared_hash[:2] / shared_hash).exists()
