"""Object GC + manifest_objects index + storage stats."""
from __future__ import annotations

import hashlib
import json
import sqlite3


def _sha256(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def _canonical_manifest(entries):
    items = sorted(entries, key=lambda e: e[0])
    payload = {"format": 1, "entries": [
        {"path": p, "hash": _sha256(body), "size": len(body)} for p, body in items
    ]}
    raw = json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    return raw, _sha256(raw)


def _put(client, body):
    h = _sha256(body)
    client.put(f"/api/objects/{h}", data=body)
    return h


def _upload(client, files):
    for _, b in files:
        _put(client, b)
    raw, h = _canonical_manifest(files)
    client.post("/api/manifests", data=raw, content_type="application/json")
    return h


def _commit(client, world, base, mh):
    g = client.post(f"/api/worlds/{world}/lease/acquire",
                    json={"account": "matt", "display_name": "Matt",
                          "base_version": base}).get_json()
    return client.post(f"/api/worlds/{world}/commit", json={
        "lease_token": g["lease_token"], "base_version": base, "manifest_hash": mh,
    })


def test_manifest_hashes_cached_on_upload(client, server):
    """v1.1.2: manifest_objects table is gone; live-object derivation
    flows through the per-manifest hash cache (populated eagerly by
    post_manifest) and falls back to JSON parsing on miss."""
    h1 = _put(client, b"alpha")
    h2 = _put(client, b"beta")
    raw, mh = _canonical_manifest([("a", b"alpha"), ("b", b"beta")])
    client.post("/api/manifests", data=raw, content_type="application/json")
    # The cache is populated eagerly by the upload handler.
    assert server._object_hashes_for_manifest(mh) == frozenset({h1, h2})
    # Invalidate to prove the disk-read fallback works too.
    server._drop_manifest_hashes(mh)
    assert server._object_hashes_for_manifest(mh) == frozenset({h1, h2})


def test_storage_stats_dedup_ratio(client, server, world):
    """Two commits sharing one object → dedup ratio > 1."""
    mh1 = _upload(client, [("a.dat", b"shared"), ("b.dat", b"unique-v1")])
    _commit(client, world, 0, mh1)
    mh2 = _upload(client, [("a.dat", b"shared"), ("b.dat", b"unique-v2")])
    _commit(client, world, 1, mh2)

    stats = client.get("/api/admin/storage").get_json()
    # 3 unique objects on disk: "shared", "unique-v1", "unique-v2".
    assert stats["live_objects"] == 3
    # Logical = sum over both versions = 2 * (len("shared") + 7) = 26 bytes.
    # Live = 6 + 9 + 9 = 24 bytes (shared counted once).
    assert stats["live_bytes"] == 6 + 9 + 9
    assert stats["logical_bytes"] == 2 * (6 + 9)
    assert stats["dedup_ratio"] > 1.0
    assert stats["orphan_objects"] == 0


def test_gc_removes_orphan_objects(client, server, world):
    # Commit one version that references one object.
    mh = _upload(client, [("a.dat", b"kept")])
    _commit(client, world, 0, mh)

    # Upload an extra object the manifest doesn't reference — orphan.
    orphan_hash = _put(client, b"orphan content")
    assert (server.OBJECTS_DIR / orphan_hash[:2] / orphan_hash).exists()

    stats = client.get("/api/admin/storage").get_json()
    assert stats["orphan_objects"] == 1

    # Run GC directly via the helper (admin form path needs a session).
    # Pass safety_window=0 so the just-uploaded test object isn't kept
    # alive by the in-flight-upload guard.
    result = server._gc_objects_and_manifests(
        sqlite3.connect(server.DB_PATH, isolation_level=None),
        safety_window_seconds=-1)
    assert result["removed_objects"] == 1
    assert not (server.OBJECTS_DIR / orphan_hash[:2] / orphan_hash).exists()

    stats = client.get("/api/admin/storage").get_json()
    assert stats["orphan_objects"] == 0


def test_gc_removes_orphan_manifests(client, server, world):
    """Manifests that no world_versions row points at get swept."""
    # Live manifest (committed) — stays.
    mh_live = _upload(client, [("a.dat", b"x")])
    _commit(client, world, 0, mh_live)
    # Orphan manifest — uploaded but never committed.
    raw, mh_orphan = _canonical_manifest([("a.dat", b"x")])
    # Already-uploaded object 'x' is enough; just register a different manifest.
    raw2, mh_orphan2 = _canonical_manifest([("a.dat", b"x"), ("b.dat", b"x")])
    client.post("/api/manifests", data=raw2, content_type="application/json")

    server._gc_objects_and_manifests(
        sqlite3.connect(server.DB_PATH, isolation_level=None),
        safety_window_seconds=-1)

    db = sqlite3.connect(server.DB_PATH)
    surviving = {r[0] for r in db.execute("SELECT hash FROM manifests").fetchall()}
    assert mh_live in surviving
    assert mh_orphan2 not in surviving
