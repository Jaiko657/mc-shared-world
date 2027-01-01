"""Phase 2 of the htmx admin conversion (v1.1.9).

Every action endpoint on the world-detail page is now dual-mode:
htmx callers get a fragment + toast; non-htmx callers keep the old
302+flash flow. These tests pin the contract for each endpoint.
"""
from __future__ import annotations

import json
import secrets
import sqlite3


def _make_admin(server):
    user_id = "admin1"
    token = secrets.token_urlsafe(16)
    conn = sqlite3.connect(server.DB_PATH)
    try:
        conn.execute(
            "INSERT INTO users (user_id, display_name, auth_secret_hash, is_admin, created_at) "
            "VALUES (?, ?, ?, 1, ?)",
            (user_id, "Admin One", server.hash_secret(token), server.now_seconds()),
        )
        conn.commit()
    finally:
        conn.close()
    return user_id, token


def _sign_in(client, user_id, token):
    r = client.post("/admin/login",
                    data={"user_id": user_id, "token": token},
                    follow_redirects=False)
    assert r.status_code in (302, 303)


def _csrf_token(client):
    r = client.get("/admin/")
    body = r.get_data(as_text=True)
    import re
    m = re.search(r'name="csrf_token" value="([^"]+)"', body)
    assert m, "csrf token not found"
    return m.group(1)


def _htmx_headers(csrf):
    return {"HX-Request": "true", "X-CSRF-Token": csrf}


# -- Full page + content partial route -------------------------------------

def test_world_detail_full_page_has_content_wrapper(server, client, world):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    r = client.get(f"/admin/worlds/{world}")
    assert r.status_code == 200
    body = r.get_data(as_text=True)
    # The htmx swap target is the same id whether we land here by direct
    # navigation or via the partial route. Every form on this page
    # targets it; if it goes missing every action breaks.
    assert 'id="world-detail-content"' in body
    # And it carries its own auto-refresh polling.
    assert 'hx-trigger="every' in body


def test_world_detail_partial_returns_fragment(server, client, world):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    r = client.get(f"/admin/worlds/{world}/_partials/content",
                   headers={"HX-Request": "true"})
    assert r.status_code == 200
    assert r.headers.get("Cache-Control") == "no-store"
    body = r.get_data(as_text=True)
    # Fragment — no <html> wrapper.
    assert "<html" not in body.lower()
    assert 'id="world-detail-content"' in body


# -- Action endpoints: each must dual-mode --------------------------------

def _world_force_release(server, client, world):
    """Push the world into LEASED state so force-release has something to
    do; otherwise the endpoint short-circuits with an error toast."""
    conn = sqlite3.connect(server.DB_PATH)
    try:
        conn.execute(
            "UPDATE worlds SET state='LEASED', lease_owner_account='somebody', "
            "                  lease_owner_display_name='Somebody', "
            "                  lease_token_hash='x', lease_expires_at=? "
            " WHERE world_id=?",
            (server.now_seconds() + 60, world))
        conn.commit()
    finally:
        conn.close()


def test_force_release_htmx_returns_fragment_with_toast(server, client, world):
    _world_force_release(server, client, world)
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    csrf = _csrf_token(client)
    r = client.post(f"/admin/worlds/{world}/release-lease",
                    headers=_htmx_headers(csrf))
    assert r.status_code == 200
    body = r.get_data(as_text=True)
    assert 'id="world-detail-content"' in body
    bag = json.loads(r.headers["HX-Trigger"])
    assert bag["toast"]["level"] == "ok"
    assert "AVAILABLE" in bag["toast"]["msg"]


def test_force_release_legacy_form_still_redirects(server, client, world):
    _world_force_release(server, client, world)
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    csrf = _csrf_token(client)
    r = client.post(f"/admin/worlds/{world}/release-lease",
                    data={"csrf_token": csrf}, follow_redirects=False)
    assert r.status_code in (302, 303)
    assert f"/admin/worlds/{world}" in r.headers["Location"]


def test_acl_grant_htmx(server, client, world):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    csrf = _csrf_token(client)
    # Create a target user to grant to.
    conn = sqlite3.connect(server.DB_PATH)
    conn.execute(
        "INSERT INTO users (user_id, display_name, auth_secret_hash, is_admin, created_at) "
        "VALUES ('player1', 'Player One', 'x', 0, ?)",
        (server.now_seconds(),))
    conn.commit()
    conn.close()
    r = client.post(f"/admin/worlds/{world}/acl/grant",
                    data={"user_id": "player1", "csrf_token": csrf},
                    headers=_htmx_headers(csrf))
    assert r.status_code == 200, r.get_data(as_text=True)[:300]
    body = r.get_data(as_text=True)
    # Granted user must now appear in the swapped ACL table.
    assert "player1" in body
    assert "Player One" in body
    bag = json.loads(r.headers["HX-Trigger"])
    assert "Granted" in bag["toast"]["msg"]


def test_invite_create_htmx_inlines_the_fresh_code(server, client, world):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    csrf = _csrf_token(client)
    r = client.post(f"/admin/worlds/{world}/invites/create",
                    headers=_htmx_headers(csrf))
    assert r.status_code == 200
    body = r.get_data(as_text=True)
    # The 5-digit code must appear once in the rendered fragment, NOT be
    # round-tripped through the Flask session (which would be invisible
    # to an htmx swap).
    assert 'class="invite-code-big' in body
    # And the rendered code is 5 digits between the spans.
    import re
    m = re.search(r'class="invite-code-big[^"]*"[^>]*>\s*(\d{5})\s*<', body)
    assert m, "5-digit invite code not surfaced in the htmx response"


def test_delete_world_htmx_uses_hx_redirect(server, client, world):
    """Delete leaves no world to render — server must navigate the
    browser to the dashboard via HX-Redirect, not try to swap a fragment
    for a world that no longer exists."""
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    csrf = _csrf_token(client)
    r = client.post(f"/admin/worlds/{world}/delete",
                    data={"confirm_name": "TestWorld", "csrf_token": csrf},
                    headers=_htmx_headers(csrf))
    assert r.status_code == 200
    assert r.headers.get("HX-Redirect", "").rstrip("/") == "/admin"
