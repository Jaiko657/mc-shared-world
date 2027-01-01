"""manifest upload: shape validation, object existence check, idempotency."""
from __future__ import annotations

import hashlib
import json


def _sha256(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def _canonical_manifest(entries: list[tuple[str, bytes]]) -> tuple[bytes, str]:
    """Build canonical JSON for (path, body) pairs. Returns (json_bytes, manifest_hash)."""
    items = sorted(entries, key=lambda e: e[0])
    payload = {"format": 1, "entries": [
        {"path": p, "hash": _sha256(body), "size": len(body)} for p, body in items
    ]}
    raw = json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    return raw, _sha256(raw)


def _put_object(client, body: bytes) -> str:
    h = _sha256(body)
    r = client.put(f"/api/objects/{h}", data=body)
    assert r.status_code == 200
    return h


def test_post_manifest_happy_path(client):
    _put_object(client, b"alpha")
    _put_object(client, b"beta")
    raw, h = _canonical_manifest([("a.dat", b"alpha"), ("b.dat", b"beta")])
    r = client.post("/api/manifests", data=raw, content_type="application/json")
    assert r.status_code == 200, r.get_data(as_text=True)
    body = r.get_json()
    assert body["hash"] == h
    assert body["entry_count"] == 2
    assert body["total_size_bytes"] == len(b"alpha") + len(b"beta")


def test_get_manifest_returns_same_bytes(client):
    _put_object(client, b"alpha")
    raw, h = _canonical_manifest([("a.dat", b"alpha")])
    client.post("/api/manifests", data=raw, content_type="application/json")
    r = client.get(f"/api/manifests/{h}")
    assert r.status_code == 200
    assert r.data == raw


def test_post_manifest_rejects_missing_object(client):
    raw, _ = _canonical_manifest([("a.dat", b"never uploaded")])
    r = client.post("/api/manifests", data=raw, content_type="application/json")
    assert r.status_code == 409


def test_post_manifest_rejects_bad_format(client):
    bad = json.dumps({"format": 999, "entries": []}).encode("utf-8")
    r = client.post("/api/manifests", data=bad, content_type="application/json")
    assert r.status_code == 400


def test_post_manifest_rejects_invalid_path(client):
    body = json.dumps({"format": 1, "entries": [
        {"path": "../etc/passwd", "hash": _sha256(b"x"), "size": 1},
    ]}).encode("utf-8")
    r = client.post("/api/manifests", data=body, content_type="application/json")
    assert r.status_code == 400


def test_post_manifest_rejects_unsorted_entries(client):
    _put_object(client, b"a")
    _put_object(client, b"b")
    # Manually unsort: server enforces canonical sort.
    body = json.dumps({"format": 1, "entries": [
        {"path": "b.dat", "hash": _sha256(b"b"), "size": 1},
        {"path": "a.dat", "hash": _sha256(b"a"), "size": 1},
    ]}, separators=(",", ":")).encode("utf-8")
    r = client.post("/api/manifests", data=body, content_type="application/json")
    assert r.status_code == 400


def test_post_manifest_is_idempotent(client):
    _put_object(client, b"x")
    raw, h = _canonical_manifest([("x.dat", b"x")])
    r1 = client.post("/api/manifests", data=raw, content_type="application/json")
    r2 = client.post("/api/manifests", data=raw, content_type="application/json")
    assert r1.status_code == r2.status_code == 200
    assert r1.get_json()["hash"] == r2.get_json()["hash"] == h


def test_empty_manifest_is_valid(client):
    raw, h = _canonical_manifest([])
    r = client.post("/api/manifests", data=raw, content_type="application/json")
    assert r.status_code == 200
    assert r.get_json() == {"hash": h, "total_size_bytes": 0, "entry_count": 0}


def _region_manifest(region_path: str, region_size: int,
                     chunks: list[tuple[int, int, bytes, int]]) -> tuple[bytes, str]:
    """Build a canonical region-kind manifest for the chunk-aware tests.
    chunks: list of (x, z, payload_bytes, timestamp)."""
    sorted_chunks = sorted(chunks, key=lambda c: c[1] * 32 + c[0])
    chunk_objs = [
        {"x": x, "z": z, "h": _sha256(payload),
         "s": len(payload), "t": ts}
        for x, z, payload, ts in sorted_chunks
    ]
    payload = {"format": 1, "entries": [
        {"path": region_path, "kind": "region", "size": region_size, "chunks": chunk_objs},
    ]}
    raw = json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    return raw, _sha256(raw)


def test_post_region_manifest_happy_path(client):
    # Upload three chunk objects then a region manifest referencing them.
    p0 = b"chunk-zero-payload-bytes"
    p1 = b"chunk-one-payload-bytes-here"
    p2 = b"chunk-two-payload-bytes-final"
    for p in (p0, p1, p2):
        _put_object(client, p)
    raw, h = _region_manifest("region/r.0.0.mca", 4096 * 4, [
        (0, 0, p0, 1715000000),
        (1, 0, p1, 1715000001),
        (0, 1, p2, 1715000002),
    ])
    r = client.post("/api/manifests", data=raw, content_type="application/json")
    assert r.status_code == 200, r.get_data(as_text=True)
    body = r.get_json()
    assert body["hash"] == h
    assert body["entry_count"] == 1
    assert body["total_size_bytes"] == 4096 * 4


def test_post_region_manifest_rejects_missing_chunk(client):
    p = b"actually-uploaded"
    _put_object(client, p)
    raw, _ = _region_manifest("region/r.0.0.mca", 8192, [
        (0, 0, p, 1),
        (1, 0, b"never-uploaded", 2),
    ])
    r = client.post("/api/manifests", data=raw, content_type="application/json")
    assert r.status_code == 409


def test_post_region_manifest_rejects_duplicate_chunk_slot(client):
    p = b"x"
    _put_object(client, p)
    body = json.dumps({"format": 1, "entries": [
        {"path": "region/r.0.0.mca", "kind": "region", "size": 8192, "chunks": [
            {"x": 0, "z": 0, "h": _sha256(p), "s": 1, "t": 1},
            {"x": 0, "z": 0, "h": _sha256(p), "s": 1, "t": 1},
        ]},
    ]}, separators=(",", ":")).encode("utf-8")
    r = client.post("/api/manifests", data=body, content_type="application/json")
    assert r.status_code == 400


def test_post_region_manifest_rejects_unsorted_chunks(client):
    p = b"x"
    _put_object(client, p)
    body = json.dumps({"format": 1, "entries": [
        {"path": "region/r.0.0.mca", "kind": "region", "size": 8192, "chunks": [
            {"x": 1, "z": 0, "h": _sha256(p), "s": 1, "t": 1},
            {"x": 0, "z": 0, "h": _sha256(p), "s": 1, "t": 1},
        ]},
    ]}, separators=(",", ":")).encode("utf-8")
    r = client.post("/api/manifests", data=body, content_type="application/json")
    assert r.status_code == 400


def test_post_manifest_accepts_gzip(client):
    """Gzipped manifest POST should decode and behave identically."""
    import gzip
    _put_object(client, b"alpha")
    _put_object(client, b"beta")
    raw, h = _canonical_manifest([("a.dat", b"alpha"), ("b.dat", b"beta")])
    gz = gzip.compress(raw)
    r = client.post("/api/manifests", data=gz,
                    content_type="application/json",
                    headers={"Content-Encoding": "gzip"})
    assert r.status_code == 200, r.get_data(as_text=True)
    assert r.get_json()["hash"] == h


def test_post_region_manifest_rejects_unknown_kind(client):
    body = json.dumps({"format": 1, "entries": [
        {"path": "r.dat", "kind": "weird", "size": 0, "chunks": []},
    ]}, separators=(",", ":")).encode("utf-8")
    r = client.post("/api/manifests", data=body, content_type="application/json")
    assert r.status_code == 400


def _region(path, chunks):
    """chunks: {slot: body}"""
    return {"path": path, "kind": "region", "size": 8192, "chunks": [
        {"x": i % 32, "z": i // 32, "h": _sha256(b), "s": len(b), "t": 0} for i, b in sorted(chunks.items())]}


def _dump(entries):
    raw = json.dumps({"format": 1, "entries": sorted(entries, key=lambda e: e["path"])},
                     separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    return raw, _sha256(raw)


def _stored_base(client):
    for body in (b"a", b"b", b"c", b"old"):
        _put_object(client, body)
    raw, h = _dump([_region("region/r.0.0.mca", {0: b"a", 1: b"b", 40: b"c"}),
                    {"path": "gone.dat", "hash": _sha256(b"old"), "size": 3}])
    assert client.post("/api/manifests", data=raw).status_code == 200
    return h


def test_manifest_changes_give_the_same_manifest_as_sending_it_whole(client):
    base = _stored_base(client)
    _put_object(client, b"new")
    want, h = _dump([_region("region/r.0.0.mca", {0: b"a", 1: b"new", 2: b"b"}),
                     {"path": "d\u00e9j\u00e0.dat", "hash": _sha256(b"new"), "size": 3}])
    entry = _region("region/r.0.0.mca", {1: b"new", 2: b"b"}) | {"gone": [40]}
    r = client.post("/api/manifests/_changes", json={
        "base": base, "hash": h, "removed": ["gone.dat"],
        "entries": [entry, {"path": "d\u00e9j\u00e0.dat", "hash": _sha256(b"new"), "size": 3}]})
    assert r.status_code == 200, r.get_data(as_text=True)
    assert r.get_json()["hash"] == h
    assert client.get(f"/api/manifests/{h}").data == want


def test_manifest_changes_are_refused_when_they_cannot_be_trusted(client):
    base = _stored_base(client)
    _, missing = _dump([{"path": "x.dat", "hash": _sha256(b"never sent"), "size": 1}])
    change = {"base": base, "hash": missing, "removed": ["region/r.0.0.mca", "gone.dat"],
              "entries": [{"path": "x.dat", "hash": _sha256(b"never sent"), "size": 1}]}
    post = lambda c: client.post("/api/manifests/_changes", json=c).status_code
    assert post(change) == 409                          # an object was never uploaded
    assert post(change | {"base": "0" * 64}) == 409     # unknown base
    assert post(change | {"hash": "0" * 64}) == 409     # not what was promised
    assert post(change | {"entries": [{"kind": "region"}]}) == 400
    assert post(change | {"entries": 5}) == 400
    assert post([1]) == 400
    assert client.get(f"/api/manifests/{missing}").status_code == 404
