"""Phase 3: users / events / config htmx conversion (v1.1.10).

Each page now ships as a (full, content) template pair. Action endpoints
on the users page return the content fragment for htmx callers and the
legacy 302+flash for non-htmx. The fresh-token-show flow is now inline
in the fragment (no more standalone token_shown.html redirect for htmx).
"""
from __future__ import annotations

import json
import secrets
import sqlite3


def _make_admin(server, user_id="admin1"):
    token = secrets.token_urlsafe(16)
    conn = sqlite3.connect(server.DB_PATH)
    try:
        conn.execute(
            "INSERT INTO users (user_id, display_name, auth_secret_hash, is_admin, created_at) "
            "VALUES (?, ?, ?, 1, ?)",
            (user_id, user_id.title(), server.hash_secret(token), server.now_seconds()),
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
    import re
    r = client.get("/admin/users")
    body = r.get_data(as_text=True)
    m = re.search(r'name="csrf_token" value="([^"]+)"', body)
    assert m, "csrf token not found"
    return m.group(1)


def _hx(csrf):
    return {"HX-Request": "true", "X-CSRF-Token": csrf}


# -- Partial routes exist and return fragments -----------------------------

def test_users_partial_returns_fragment(server, client):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    r = client.get("/admin/_partials/users", headers={"HX-Request": "true"})
    assert r.status_code == 200
    assert r.headers.get("Cache-Control") == "no-store"
    body = r.get_data(as_text=True)
    assert 'id="users-content"' in body
    assert "<html" not in body.lower()


def test_events_partial_returns_fragment(server, client):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    r = client.get("/admin/_partials/events", headers={"HX-Request": "true"})
    assert r.status_code == 200
    body = r.get_data(as_text=True)
    assert 'id="events-content"' in body
    assert "<html" not in body.lower()


def test_config_partial_returns_fragment(server, client):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    r = client.get("/admin/_partials/config", headers={"HX-Request": "true"})
    assert r.status_code == 200
    body = r.get_data(as_text=True)
    assert 'id="config-content"' in body


# -- Users actions: htmx mode returns the users fragment + toast ----------

def test_user_create_htmx_inlines_token_reveal(server, client):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    csrf = _csrf_token(client)
    r = client.post("/admin/users/new",
                    data={"user_id": "bob", "display_name": "Bob",
                          "csrf_token": csrf},
                    headers=_hx(csrf))
    assert r.status_code == 200, r.get_data(as_text=True)[:300]
    body = r.get_data(as_text=True)
    # Fresh-token banner present.
    assert 'id="fresh-token-banner"' in body
    # And the user appears in the swapped list.
    assert "bob" in body
    # No standalone token_shown.html redirect — no <html> wrapper.
    assert "<html" not in body.lower()


def test_user_rotate_htmx_inlines_token_reveal(server, client):
    user_id, token = _make_admin(server)
    _make_admin(server, user_id="bob")
    _sign_in(client, user_id, token)
    csrf = _csrf_token(client)
    r = client.post("/admin/users/bob/rotate",
                    data={"csrf_token": csrf}, headers=_hx(csrf))
    assert r.status_code == 200
    body = r.get_data(as_text=True)
    assert 'id="fresh-token-banner"' in body
    assert "rotated" in body.lower()


def test_user_delete_htmx_swaps_list_and_toasts(server, client):
    user_id, token = _make_admin(server)
    _make_admin(server, user_id="bob")
    _sign_in(client, user_id, token)
    csrf = _csrf_token(client)
    r = client.post("/admin/users/bob/delete",
                    data={"csrf_token": csrf}, headers=_hx(csrf))
    assert r.status_code == 200
    body = r.get_data(as_text=True)
    # bob's row gone from the swapped list (case-sensitive code tag).
    assert "<code>bob</code>" not in body
    # Toast confirms.
    bag = json.loads(r.headers["HX-Trigger"])
    assert "Deleted" in bag["toast"]["msg"]


def test_user_delete_self_blocked(server, client):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    csrf = _csrf_token(client)
    r = client.post(f"/admin/users/{user_id}/delete",
                    data={"csrf_token": csrf}, headers=_hx(csrf))
    # Error toast, no row deleted, swap still happens.
    assert r.status_code == 200
    bag = json.loads(r.headers["HX-Trigger"])
    assert bag["toast"]["level"] == "error"


# -- Events: pagination / filter links carry hx-* attrs -------------------

def test_events_links_are_htmx_armed(server, client):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    r = client.get("/admin/events")
    body = r.get_data(as_text=True)
    # The "Show system events" link is htmx-driven now.
    assert 'hx-get=' in body
    assert 'hx-target="#events-content"' in body


def test_events_partial_pushes_url(server, client):
    """The hx-push-url makes the address bar match the swapped content so
    refresh / share / open-in-new-tab keep working."""
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    r = client.get("/admin/events")
    body = r.get_data(as_text=True)
    assert 'hx-push-url=' in body
