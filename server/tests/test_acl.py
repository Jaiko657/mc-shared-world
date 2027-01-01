"""World ACLs: auto-grant on create, gate world-scoped endpoints, filter
list, admin grant/revoke."""
from __future__ import annotations

import hashlib
import sqlite3 as _sq


def _register_user(server, user_id: str, token: str, is_admin: bool = False) -> dict:
    conn = _sq.connect(server.DB_PATH)
    conn.execute(
        "INSERT OR REPLACE INTO users (user_id, display_name, auth_secret_hash, "
        "                              is_admin, created_at) "
        "VALUES (?, ?, ?, ?, 0)",
        (user_id, user_id.title(), server.hash_secret(token), 1 if is_admin else 0)
    )
    conn.commit(); conn.close()
    return {"Authorization": f"Bearer {token}"}


def test_creator_gets_owner_role_in_auth_mode(client, server):
    alice = _register_user(server, "alice", "alice-tok")
    r = client.post("/api/worlds", json={"display_name": "Alice's World"}, headers=alice)
    assert r.status_code == 200
    wid = r.get_json()["world_id"]
    db = _sq.connect(server.DB_PATH); db.row_factory = _sq.Row
    rows = db.execute(
        "SELECT user_id, role, granted_by FROM world_acl WHERE world_id = ?", (wid,)
    ).fetchall()
    assert len(rows) == 1
    assert rows[0]["user_id"] == "alice"
    assert rows[0]["role"] == "owner"
    assert rows[0]["granted_by"] == "alice"


def test_other_user_gets_403_until_granted(client, server):
    alice = _register_user(server, "alice", "alice-tok")
    bob = _register_user(server, "bob", "bob-tok")
    wid = client.post("/api/worlds", json={"display_name": "Private"},
                      headers=alice).get_json()["world_id"]

    # Bob has no role yet.
    r = client.get(f"/api/worlds/{wid}/status", headers=bob)
    assert r.status_code == 403

    r = client.post(f"/api/worlds/{wid}/lease/acquire",
                    json={"base_version": 0}, headers=bob)
    assert r.status_code == 403

    # Owner alice can still play.
    assert client.get(f"/api/worlds/{wid}/status", headers=alice).status_code == 200


def test_admin_grants_player_role_and_bob_can_play(client, server):
    alice = _register_user(server, "alice", "alice-tok")
    bob = _register_user(server, "bob", "bob-tok")
    admin = _register_user(server, "admin", "admin-tok", is_admin=True)
    wid = client.post("/api/worlds", json={"display_name": "Coop"},
                      headers=alice).get_json()["world_id"]

    # Log admin into the dashboard session.
    with client.session_transaction() as sess:
        sess["admin_user"] = "admin"
        sess["csrf"] = "tok"

    r = client.post(f"/admin/worlds/{wid}/acl/grant",
                    data={"csrf_token": "tok", "user_id": "bob"})
    assert r.status_code in (200, 302)

    # Bob can now read status and acquire a lease.
    assert client.get(f"/api/worlds/{wid}/status", headers=bob).status_code == 200
    r = client.post(f"/api/worlds/{wid}/lease/acquire",
                    json={"base_version": 0}, headers=bob)
    assert r.status_code == 200


def test_list_worlds_filters_by_acl_for_non_admin(client, server):
    alice = _register_user(server, "alice", "alice-tok")
    bob = _register_user(server, "bob", "bob-tok")
    admin = _register_user(server, "admin", "admin-tok", is_admin=True)

    w_alice = client.post("/api/worlds", json={"display_name": "Alice Solo"},
                          headers=alice).get_json()["world_id"]
    w_bob = client.post("/api/worlds", json={"display_name": "Bob Solo"},
                        headers=bob).get_json()["world_id"]

    # Alice sees only her world.
    alice_list = {w["world_id"] for w in client.get("/api/worlds", headers=alice).get_json()["worlds"]}
    assert alice_list == {w_alice}

    bob_list = {w["world_id"] for w in client.get("/api/worlds", headers=bob).get_json()["worlds"]}
    assert bob_list == {w_bob}

    # Admin sees both.
    admin_list = {w["world_id"] for w in client.get("/api/worlds", headers=admin).get_json()["worlds"]}
    assert admin_list == {w_alice, w_bob}


def test_admin_revoke_drops_access(client, server):
    alice = _register_user(server, "alice", "alice-tok")
    bob = _register_user(server, "bob", "bob-tok")
    admin = _register_user(server, "admin", "admin-tok", is_admin=True)
    wid = client.post("/api/worlds", json={"display_name": "Reversible"},
                      headers=alice).get_json()["world_id"]
    with client.session_transaction() as sess:
        sess["admin_user"] = "admin"; sess["csrf"] = "tok"

    client.post(f"/admin/worlds/{wid}/acl/grant",
                data={"csrf_token": "tok", "user_id": "bob"})
    assert client.get(f"/api/worlds/{wid}/status", headers=bob).status_code == 200

    client.post(f"/admin/worlds/{wid}/acl/revoke",
                data={"csrf_token": "tok", "user_id": "bob"})
    assert client.get(f"/api/worlds/{wid}/status", headers=bob).status_code == 403


def test_owner_cannot_be_revoked(client, server):
    alice = _register_user(server, "alice", "alice-tok")
    admin = _register_user(server, "admin", "admin-tok", is_admin=True)
    wid = client.post("/api/worlds", json={"display_name": "Owned"},
                      headers=alice).get_json()["world_id"]
    with client.session_transaction() as sess:
        sess["admin_user"] = "admin"; sess["csrf"] = "tok"

    # Try to revoke the owner — should refuse and the row stays.
    client.post(f"/admin/worlds/{wid}/acl/revoke",
                data={"csrf_token": "tok", "user_id": "alice"})
    db = _sq.connect(server.DB_PATH); db.row_factory = _sq.Row
    row = db.execute("SELECT role FROM world_acl WHERE world_id = ? AND user_id = 'alice'",
                     (wid,)).fetchone()
    assert row is not None and row["role"] == "owner"


def test_admin_bypasses_acl(client, server):
    """An admin without an explicit ACL row still sees & plays everything."""
    alice = _register_user(server, "alice", "alice-tok")
    admin = _register_user(server, "admin", "admin-tok", is_admin=True)
    wid = client.post("/api/worlds", json={"display_name": "Watched"},
                      headers=alice).get_json()["world_id"]

    # admin has no world_acl row for this world but is_admin=1.
    assert client.get(f"/api/worlds/{wid}/status", headers=admin).status_code == 200
    r = client.post(f"/api/worlds/{wid}/lease/acquire",
                    json={"base_version": 0}, headers=admin)
    assert r.status_code == 200


def test_dev_mode_still_open(client, world):
    """The existing dev-mode tests run with no users registered — the
    fixture's anonymous client must continue to have full access."""
    # `world` fixture creates a world in dev mode (no bearer). The same
    # anonymous client should be able to acquire its lease.
    r = client.post(f"/api/worlds/{world}/lease/acquire",
                    json={"account": "matt", "display_name": "Matt", "base_version": 0})
    assert r.status_code == 200


def test_admin_api_rejects_ordinary_players(client, server):
    bob = _register_user(server, "bob", "bob-tok")
    admin = _register_user(server, "admin", "admin-tok", is_admin=True)
    for path in ("/api/admin/storage", "/api/admin/audit-events"):
        assert client.get(path, headers=bob).status_code == 403
        assert client.get(path, headers=admin).status_code == 200


def test_version_list_requires_world_access(client, server):
    alice = _register_user(server, "alice", "alice-tok")
    bob = _register_user(server, "bob", "bob-tok")
    wid = client.post("/api/worlds", json={"display_name": "Private"},
                      headers=alice).get_json()["world_id"]
    assert client.get(f"/api/worlds/{wid}/versions", headers=bob).status_code == 403
    assert client.get(f"/api/worlds/{wid}/versions", headers=alice).status_code == 200
