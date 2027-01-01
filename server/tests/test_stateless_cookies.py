"""Phase 5: stateless admin auth + CSRF cookies (v1.1.12).

The Python implementation should now match what the Rust/axum port will
do byte-for-byte. These tests pin the wire shape so the port has a
spec to verify against.
"""
from __future__ import annotations

import json
import re
import secrets
import sqlite3
import time


def _make_admin(server):
    user_id = "admin1"
    token = secrets.token_urlsafe(16)
    conn = sqlite3.connect(server.DB_PATH)
    try:
        conn.execute(
            "INSERT INTO users (user_id, display_name, auth_secret_hash, is_admin, created_at) "
            "VALUES (?, ?, ?, 1, ?)",
            (user_id, "Admin", server.hash_secret(token), server.now_seconds()),
        )
        conn.commit()
    finally:
        conn.close()
    return user_id, token


# -- _sign_admin_auth / _verify_admin_auth round-trip ---------------------

def test_signed_cookie_round_trip(server):
    cookie = server._sign_admin_auth("alice")
    assert server._verify_admin_auth(cookie) == "alice"


def test_signed_cookie_rejects_tampered_payload(server):
    cookie = server._sign_admin_auth("alice")
    head, body, mac = cookie.rsplit(".", 2)
    # Flip a bit in the payload.
    tampered = head + "." + body.replace("a", "b", 1) + "." + mac
    assert server._verify_admin_auth(tampered) is None


def test_signed_cookie_rejects_tampered_mac(server):
    cookie = server._sign_admin_auth("alice")
    head, body, mac = cookie.rsplit(".", 2)
    tampered = head + "." + body + "." + mac[:-2] + "AA"
    assert server._verify_admin_auth(tampered) is None


def test_signed_cookie_rejects_expired(server, monkeypatch):
    # Mint a cookie whose embedded exp is in the past, then verify.
    real_time = time.time
    fake_now = real_time() - server.ADMIN_SESSION_TTL - 5
    monkeypatch.setattr(server.time, "time", lambda: fake_now)
    cookie = server._sign_admin_auth("alice")
    monkeypatch.undo()
    # Now real time is in effect again; exp is well in the past.
    assert server._verify_admin_auth(cookie) is None


def test_signed_cookie_rejects_garbage(server):
    assert server._verify_admin_auth(None) is None
    assert server._verify_admin_auth("") is None
    assert server._verify_admin_auth("nope") is None
    assert server._verify_admin_auth("v1.x") is None
    assert server._verify_admin_auth("v2.x.y") is None


# -- Login sets both cookies; logout clears them --------------------------

def test_login_sets_both_cookies(server, client):
    user_id, token = _make_admin(server)
    r = client.post("/admin/login",
                    data={"user_id": user_id, "token": token},
                    follow_redirects=False)
    assert r.status_code in (302, 303)
    # Werkzeug test client returns Set-Cookie headers as a list.
    set_cookies = " ; ".join(r.headers.get_all("Set-Cookie"))
    assert "admin_auth=" in set_cookies
    assert "csrf=" in set_cookies
    assert "HttpOnly" in set_cookies  # at least one is HttpOnly (admin_auth)


def test_logout_clears_both_cookies(server, client):
    user_id, token = _make_admin(server)
    client.post("/admin/login", data={"user_id": user_id, "token": token})
    # Pull csrf from a page to satisfy _csrf_check.
    body = client.get("/admin/").get_data(as_text=True)
    m = re.search(r'name="csrf_token" value="([^"]+)"', body)
    csrf = m.group(1)
    r = client.post("/admin/logout",
                    data={"csrf_token": csrf}, follow_redirects=False)
    headers = " ; ".join(r.headers.get_all("Set-Cookie"))
    # Deleted cookies are signalled by an Expires=… in the past.
    assert "admin_auth=" in headers
    assert "csrf=" in headers
    # And the value is empty / past-expiry.
    assert "Expires=" in headers or "Max-Age=0" in headers


# -- Authenticated request works using ONLY the new cookie ---------------

def test_admin_auth_cookie_alone_is_enough(server, client):
    """Strip the Flask session cookie; the signed admin_auth alone must
    grant access. This proves the verifier doesn't secretly depend on
    session state — the Rust port will need this property."""
    user_id, token = _make_admin(server)
    client.post("/admin/login", data={"user_id": user_id, "token": token})
    # Mint a fresh client that has only the admin_auth cookie.
    auth = client.get_cookie("admin_auth")
    csrf = client.get_cookie("csrf")
    assert auth and csrf
    fresh = server.app.test_client()
    fresh.set_cookie("admin_auth", auth.value, domain="localhost")
    fresh.set_cookie("csrf", csrf.value, domain="localhost")
    r = fresh.get("/admin/")
    assert r.status_code == 200
    assert "Dashboard" in r.get_data(as_text=True)


# -- Double-submit CSRF: cookie + header must match -----------------------

def test_csrf_double_submit_passes(server, client):
    user_id, token = _make_admin(server)
    client.post("/admin/login", data={"user_id": user_id, "token": token})
    csrf = client.get_cookie("csrf").value
    # Run-GC with matching header.
    r = client.post("/admin/gc",
                    headers={"HX-Request": "true", "X-CSRF-Token": csrf})
    assert r.status_code == 204, r.get_data(as_text=True)[:200]


def test_csrf_mismatch_rejected(server, client):
    user_id, token = _make_admin(server)
    client.post("/admin/login", data={"user_id": user_id, "token": token})
    r = client.post("/admin/gc",
                    headers={"HX-Request": "true",
                             "X-CSRF-Token": "wrong-value"})
    assert r.status_code == 403
