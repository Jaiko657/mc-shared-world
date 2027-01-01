"""Phase 4: top-nav single-document shell (v1.1.11).

Each top-nav link is htmx-armed (hx-get pointing at a partial route,
hx-target="#admin-content", hx-push-url) and falls back to its href on
no-JS. Each partial route emits HX-Trigger {setTitle, setActiveNav}
so document.title + the .active class stay in sync with the rendered
fragment.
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
            (user_id, "Admin", server.hash_secret(token), server.now_seconds()),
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


# -- Shell carries the swap target + htmx-armed nav links -----------------

def test_shell_has_admin_content_swap_target(server, client):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    r = client.get("/admin/")
    body = r.get_data(as_text=True)
    # Every nav swap targets #admin-content.
    assert 'id="admin-content"' in body


def test_nav_links_are_htmx_armed(server, client):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    r = client.get("/admin/")
    body = r.get_data(as_text=True)
    for which in ("dashboard", "users", "events", "config"):
        assert f'data-nav="{which}"' in body, f"missing data-nav={which}"
    # hx-get + hx-target on each.
    assert body.count('hx-target="#admin-content"') >= 4
    assert body.count('hx-push-url=') >= 4
    # href is kept for no-JS fallback.
    assert '/admin/users' in body
    assert '/admin/events' in body
    assert '/admin/config' in body


# -- Partial routes emit setTitle + setActiveNav --------------------------

PAGE_META = [
    ("/admin/_partials/dashboard", "Dashboard", "dashboard"),
    ("/admin/_partials/users",     "Users",     "users"),
    ("/admin/_partials/events",    "Events",    "events"),
    ("/admin/_partials/config",    "Config",    "config"),
]


def test_partials_emit_setTitle_and_setActiveNav(server, client):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    for path, title_word, nav_value in PAGE_META:
        r = client.get(path, headers={"HX-Request": "true"})
        assert r.status_code == 200, f"{path}: {r.status_code}"
        trig = r.headers.get("HX-Trigger")
        assert trig, f"{path} missing HX-Trigger"
        bag = json.loads(trig)
        assert "setTitle" in bag, path
        assert title_word in bag["setTitle"]["value"], (path, bag)
        assert bag.get("setActiveNav", {}).get("value") == nav_value, (path, bag)


# -- Sign-out via htmx returns HX-Redirect to login -----------------------

def test_logout_htmx_redirects(server, client):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    # Pull csrf token from a rendered page.
    import re
    body = client.get("/admin/").get_data(as_text=True)
    m = re.search(r'name="csrf_token" value="([^"]+)"', body)
    csrf = m.group(1)
    r = client.post("/admin/logout",
                    headers={"HX-Request": "true", "X-CSRF-Token": csrf})
    assert r.status_code == 200
    assert "/admin/login" in r.headers.get("HX-Redirect", "")
