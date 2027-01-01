"""/checkpoint endpoint: stores an autosave pointer on the world row and
extends the lease, but does NOT bump current_version. Admin can promote
the pointer to a real commit when the holder is DIRTY."""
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


def _acquire(client, world, base=0):
    return client.post(f"/api/worlds/{world}/lease/acquire", json={
        "account": "matt", "display_name": "Matt", "base_version": base,
    }).get_json()


def test_checkpoint_stores_pointer_and_keeps_lease(client, world):
    mh = _upload(client, [("level.dat", b"autosave-1")])
    grant = _acquire(client, world)
    r = client.post(f"/api/worlds/{world}/checkpoint", json={
        "lease_token": grant["lease_token"],
        "base_version": 0,
        "manifest_hash": mh,
    })
    assert r.status_code == 200, r.get_data(as_text=True)
    body = r.get_json()
    assert body["manifest_hash"] == mh
    assert body["lease_expires_at"] > grant["lease_expires_at"] - 5
    # Checkpoint must NOT bump current_version; the world stays at v0.
    status = client.get(f"/api/worlds/{world}/status").get_json()
    assert status["state"] == "LEASED"
    assert status["current_version"] == 0
    assert status["current_manifest_hash"] == ""
    # Pointer is set.
    assert status["checkpoint_manifest_hash"] == mh
    assert status["checkpoint_by"] == "matt"


def test_checkpoint_base_version_stays_at_last_commit(client, world):
    """Two checkpoints in a row both use base=0 (the last committed version)."""
    grant = _acquire(client, world)
    token = grant["lease_token"]

    mh1 = _upload(client, [("a.dat", b"first")])
    r1 = client.post(f"/api/worlds/{world}/checkpoint", json={
        "lease_token": token, "base_version": 0, "manifest_hash": mh1,
    })
    assert r1.status_code == 200

    # Still base=0 because the published version hasn't moved.
    mh2 = _upload(client, [("a.dat", b"second")])
    r2 = client.post(f"/api/worlds/{world}/checkpoint", json={
        "lease_token": token, "base_version": 0, "manifest_hash": mh2,
    })
    assert r2.status_code == 200
    status = client.get(f"/api/worlds/{world}/status").get_json()
    assert status["current_version"] == 0
    assert status["checkpoint_manifest_hash"] == mh2  # overwrites mh1


def test_commit_clears_checkpoint_pointer(client, world):
    grant = _acquire(client, world)
    token = grant["lease_token"]
    mh_cp = _upload(client, [("a.dat", b"checkpointed")])
    client.post(f"/api/worlds/{world}/checkpoint", json={
        "lease_token": token, "base_version": 0, "manifest_hash": mh_cp,
    })
    mh_commit = _upload(client, [("a.dat", b"committed")])
    r = client.post(f"/api/worlds/{world}/commit", json={
        "lease_token": token, "base_version": 0, "manifest_hash": mh_commit,
    })
    assert r.status_code == 200
    assert r.get_json()["new_version"] == 1
    status = client.get(f"/api/worlds/{world}/status").get_json()
    assert status["current_version"] == 1
    assert status["current_manifest_hash"] == mh_commit
    assert status["checkpoint_manifest_hash"] is None


def test_checkpoint_rejects_stale_base_version(client, world):
    mh = _upload(client, [("a.dat", b"x")])
    grant = _acquire(client, world)
    r = client.post(f"/api/worlds/{world}/checkpoint", json={
        "lease_token": grant["lease_token"], "base_version": 99, "manifest_hash": mh,
    })
    assert r.status_code == 409


def test_checkpoint_rejects_wrong_lease_token(client, world):
    mh = _upload(client, [("a.dat", b"x")])
    _acquire(client, world)
    r = client.post(f"/api/worlds/{world}/checkpoint", json={
        "lease_token": "fake-token", "base_version": 0, "manifest_hash": mh,
    })
    assert r.status_code == 409


def test_checkpoint_rejects_unstored_manifest(client, world):
    grant = _acquire(client, world)
    r = client.post(f"/api/worlds/{world}/checkpoint", json={
        "lease_token": grant["lease_token"], "base_version": 0,
        "manifest_hash": "f" * 64,
    })
    assert r.status_code == 409


def test_checkpoint_requires_leased_state(client, world):
    mh = _upload(client, [("a.dat", b"x")])
    r = client.post(f"/api/worlds/{world}/checkpoint", json={
        "lease_token": "any", "base_version": 0, "manifest_hash": mh,
    })
    assert r.status_code == 409


def test_checkpoint_pointer_survives_dirty_transition(client, world, server):
    """A LEASED → DIRTY transition (lease expiry) must NOT clear the
    checkpoint pointer; that's the whole reason it exists."""
    mh = _upload(client, [("a.dat", b"autosaved")])
    grant = _acquire(client, world)
    client.post(f"/api/worlds/{world}/checkpoint", json={
        "lease_token": grant["lease_token"], "base_version": 0, "manifest_hash": mh,
    })
    # Force-expire the lease by tampering with the DB directly.
    db = server.sqlite3.connect(server.DB_PATH, isolation_level=None)
    db.execute("UPDATE worlds SET lease_expires_at = 1 WHERE world_id = ?", (world,))
    db.close()
    # Next status read triggers _lazy_transition → DIRTY.
    status = client.get(f"/api/worlds/{world}/status").get_json()
    assert status["state"] == "DIRTY"
    assert status["checkpoint_manifest_hash"] == mh
    assert status["checkpoint_by"] == "matt"


def _force_dirty(server, world):
    """Expire the lease in the DB and pretend a request just hit
    _lazy_transition for the world (simulates a crashed holder)."""
    import sqlite3 as _sq
    db = _sq.connect(server.DB_PATH, isolation_level=None)
    db.execute("UPDATE worlds SET lease_expires_at = 1 WHERE world_id = ?", (world,))
    db.close()


def _admin_session(client, server):
    """Register an admin user, log them in via the test session, and
    arrange a bearer for the API routes that now require auth (the
    users table being non-empty flips the server into auth mode)."""
    import sqlite3 as _sq
    token = "test-admin-token"
    token_hash = server.hash_secret(token)
    conn = _sq.connect(server.DB_PATH)
    conn.execute("INSERT OR REPLACE INTO users (user_id, display_name, "
                 "auth_secret_hash, is_admin, created_at) "
                 "VALUES ('admin', 'Admin', ?, 1, 0)", (token_hash,))
    conn.commit(); conn.close()
    with client.session_transaction() as sess:
        sess["admin_user"] = "admin"
        sess["csrf"] = "tok"
    return {"Authorization": f"Bearer {token}"}


def test_promote_checkpoint_creates_real_version(client, world, server):
    """Admin promotes an autosave on a DIRTY world; current_version
    advances and the world becomes AVAILABLE."""
    mh = _upload(client, [("a.dat", b"autosaved-content")])
    grant = _acquire(client, world)
    client.post(f"/api/worlds/{world}/checkpoint", json={
        "lease_token": grant["lease_token"], "base_version": 0, "manifest_hash": mh,
    })
    _force_dirty(server, world)
    headers = _admin_session(client, server)
    client.get(f"/api/worlds/{world}/status", headers=headers)  # trigger DIRTY

    r = client.post(f"/admin/worlds/{world}/promote-checkpoint",
                    data={"csrf_token": "tok"})
    assert r.status_code in (200, 302)

    status = client.get(f"/api/worlds/{world}/status", headers=headers).get_json()
    assert status["state"] == "AVAILABLE"
    assert status["current_version"] == 1
    assert status["current_manifest_hash"] == mh
    assert status["checkpoint_manifest_hash"] is None


def test_promote_checkpoint_refuses_without_pointer(client, world, server):
    """No checkpoint stored → admin can't promote."""
    _acquire(client, world)
    _force_dirty(server, world)
    headers = _admin_session(client, server)
    client.get(f"/api/worlds/{world}/status", headers=headers)

    client.post(f"/admin/worlds/{world}/promote-checkpoint",
                data={"csrf_token": "tok"})
    status = client.get(f"/api/worlds/{world}/status", headers=headers).get_json()
    assert status["state"] == "DIRTY"
    assert status["current_version"] == 0


def test_an_old_autosave_is_not_offered_as_the_next_players_work(server, tmp_path, monkeypatch):
    from interleave import Explorer, Player
    explorer = Explorer(server, tmp_path, monkeypatch)
    explorer.fresh_server()
    ann, bob = Player(server, "ann"), Player(server, "bob")
    world = ann.create_world()

    def status():
        return ann.http.get(f"/api/worlds/{world}/status").get_json()

    ann.acquire(world)
    discarded = ann.upload({"region": b"ann discards this"})
    assert ann.publish("checkpoint", world, discarded) == 200
    ann.http.post(f"/api/worlds/{world}/lease/release", json={"lease_token": ann.token})
    bob.acquire(world)
    explorer.clock.now += 6001
    assert (status()["state"], status()["checkpoint_manifest_hash"]) == ("DIRTY", None)

    # The player's own autosave survives coming back after a crash.
    bob.acquire(world)
    kept = bob.upload({"region": b"bob's build"})
    assert bob.publish("checkpoint", world, kept) == 200
    explorer.clock.now += 6001
    assert status()["state"] == "DIRTY"
    bob.acquire(world)
    assert status()["checkpoint_manifest_hash"] == kept
