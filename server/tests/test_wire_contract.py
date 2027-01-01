"""Wire-contract tests for the admin HTTP surface.

Each test asserts the documented response shape (status code, headers,
body) for one endpoint. The same tests will run against the Rust/axum
port to prove parity. See docs/admin-wire-contract.md.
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
    """Pull the CSRF token off any rendered page (it's in the form fields
    and also on <body hx-headers>)."""
    r = client.get("/admin/")
    body = r.get_data(as_text=True)
    # Hidden field on logout form: <input type="hidden" name="csrf_token" value="...">
    import re
    m = re.search(r'name="csrf_token" value="([^"]+)"', body)
    assert m, "csrf token not found in rendered page"
    return m.group(1)


# -- admin_required: htmx vs direct ----------------------------------------

def test_admin_required_redirects_direct_browser(server, client):
    _make_admin(server)
    r = client.get("/admin/", follow_redirects=False)
    assert r.status_code in (302, 303)
    assert "/admin/login" in r.headers.get("Location", "")


def test_admin_required_emits_hx_redirect_for_htmx(server, client):
    """htmx-originated requests get 401 + HX-Redirect, never a 302 that
    would swap the login page into the original target."""
    _make_admin(server)
    r = client.get("/admin/", headers={"HX-Request": "true"})
    assert r.status_code == 401, r.get_data(as_text=True)[:200]
    assert "/admin/login" in r.headers.get("HX-Redirect", "")
    # Must NOT also be a 302 — htmx would chase the Location.
    assert "Location" not in r.headers


# -- Run-GC action: htmx returns 204 + toast, non-htmx returns 302 ---------

def test_admin_gc_htmx_returns_204_with_toast(server, client):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    csrf = _csrf_token(client)
    r = client.post("/admin/gc",
                    headers={"HX-Request": "true", "X-CSRF-Token": csrf})
    assert r.status_code == 204, r.get_data(as_text=True)[:200]
    trig = r.headers.get("HX-Trigger")
    assert trig, "HX-Trigger header missing"
    bag = json.loads(trig)
    assert "toast" in bag
    assert bag["toast"]["level"] == "ok"
    assert "GC started" in bag["toast"]["msg"]


def test_admin_gc_legacy_form_still_redirects(server, client):
    """Non-htmx form POST keeps the old behaviour (302 + flash) so any
    external scripts hitting this endpoint don't break on the cutover."""
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    csrf = _csrf_token(client)
    r = client.post("/admin/gc", data={"csrf_token": csrf},
                    follow_redirects=False)
    assert r.status_code in (302, 303)
    assert "/admin" in r.headers.get("Location", "")


# -- set_hx_trigger helper: merges multiple events into one header --------

def test_set_hx_trigger_merges(server):
    from flask import Flask
    app = Flask(__name__)
    with app.test_request_context("/"):
        resp = server.make_response("ok")
        server.set_hx_trigger(resp, "toast", {"level": "ok", "msg": "a"})
        server.set_hx_trigger(resp, "setTitle", {"value": "T"})
        bag = json.loads(resp.headers["HX-Trigger"])
        assert bag["toast"]["msg"] == "a"
        assert bag["setTitle"]["value"] == "T"


# -- Base shell carries hx-headers + toast zone ----------------------------

def test_base_shell_carries_hx_headers_and_toast_zone(server, client):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    r = client.get("/admin/")
    body = r.get_data(as_text=True)
    assert 'hx-headers=' in body, "body must stamp every htmx request with the CSRF token"
    assert 'X-CSRF-Token' in body
    assert 'id="toast-zone"' in body
