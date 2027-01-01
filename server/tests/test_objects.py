"""object store: PUT, GET, hash verification, idempotency, missing-list."""
from __future__ import annotations

import hashlib


def _sha256(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def test_put_object_stores_and_get_returns_same_bytes(client):
    body = b"hello shared world"
    h = _sha256(body)
    r = client.put(f"/api/objects/{h}", data=body)
    assert r.status_code == 200
    assert r.get_json() == {"ok": True, "stored": True, "size_bytes": len(body)}

    r = client.get(f"/api/objects/{h}")
    assert r.status_code == 200
    assert r.data == body


def test_put_object_is_idempotent_on_second_call(client):
    body = b"same bytes twice"
    h = _sha256(body)
    r1 = client.put(f"/api/objects/{h}", data=body)
    assert r1.status_code == 200 and r1.get_json()["stored"] is True

    r2 = client.put(f"/api/objects/{h}", data=body)
    assert r2.status_code == 200 and r2.get_json()["stored"] is False


def test_put_object_rejects_hash_mismatch(client, server):
    body = b"real body"
    wrong = _sha256(b"different")
    r = client.put(f"/api/objects/{wrong}", data=body)
    assert r.status_code == 409
    # tmp file must not survive a hash mismatch
    obj_dir = server.OBJECTS_DIR / wrong[:2]
    survivors = list(obj_dir.glob("*.tmp.*")) if obj_dir.exists() else []
    assert survivors == []
    # no DB row written
    row = server.sqlite3.connect(server.DB_PATH).execute(
        "SELECT 1 FROM storage_objects WHERE sha256 = ?", (wrong,)
    ).fetchone()
    assert row is None


def test_put_object_rejects_invalid_hash(client):
    r = client.put("/api/objects/not-a-hash", data=b"x")
    assert r.status_code == 400


def test_objects_missing_returns_only_unstored(client):
    a, b, c = b"aaa", b"bbb", b"ccc"
    ha, hb, hc = _sha256(a), _sha256(b), _sha256(c)
    client.put(f"/api/objects/{ha}", data=a)
    client.put(f"/api/objects/{hc}", data=c)

    r = client.post("/api/objects/missing", json={"hashes": [ha, hb, hc]})
    assert r.status_code == 200
    assert r.get_json() == {"missing": [hb]}


def test_objects_missing_rejects_bad_hash(client):
    r = client.post("/api/objects/missing", json={"hashes": ["bogus"]})
    assert r.status_code == 400


def test_objects_missing_handles_empty_list(client):
    r = client.post("/api/objects/missing", json={"hashes": []})
    assert r.status_code == 200
    assert r.get_json() == {"missing": []}


def test_get_unknown_object_is_404(client):
    h = _sha256(b"never uploaded")
    r = client.get(f"/api/objects/{h}")
    assert r.status_code == 404


def _parse_fetch_frames(body: bytes) -> dict[str, bytes | None]:
    """Decode the binary frame stream returned by /api/objects/_fetch.
    Returns {hash_hex: bytes_or_None}; None signals a zero-length
    frame (the server doesn't have that object)."""
    out: dict[str, bytes | None] = {}
    i = 0
    while i < len(body):
        assert i + 40 <= len(body), "truncated header"
        hash_hex = body[i:i+32].hex()
        length = int.from_bytes(body[i+32:i+40], "big")
        i += 40
        if length == 0:
            out[hash_hex] = None
            continue
        assert i + length <= len(body), "truncated payload"
        out[hash_hex] = bytes(body[i:i+length])
        i += length
    return out


def test_fetch_batch_returns_known_objects_as_frames(client):
    a, b = b"alpha-bytes", b"beta-bytes-longer-text"
    ha, hb = _sha256(a), _sha256(b)
    client.put(f"/api/objects/{ha}", data=a)
    client.put(f"/api/objects/{hb}", data=b)

    r = client.post("/api/objects/_fetch", json={"hashes": [ha, hb]})
    assert r.status_code == 200
    frames = _parse_fetch_frames(r.data)
    assert frames == {ha: a, hb: b}


def test_fetch_batch_signals_missing_with_zero_length_frame(client):
    a = b"alpha"
    ha = _sha256(a)
    client.put(f"/api/objects/{ha}", data=a)
    missing = _sha256(b"this was never uploaded")

    r = client.post("/api/objects/_fetch", json={"hashes": [ha, missing]})
    assert r.status_code == 200
    frames = _parse_fetch_frames(r.data)
    assert frames[ha] == a
    assert frames[missing] is None


def test_fetch_batch_rejects_too_many_hashes(client):
    fake = ["0" * 64] * 1001
    r = client.post("/api/objects/_fetch", json={"hashes": fake})
    assert r.status_code == 413


def test_fetch_batch_rejects_invalid_hash(client):
    r = client.post("/api/objects/_fetch", json={"hashes": ["not-a-sha256"]})
    assert r.status_code == 400
