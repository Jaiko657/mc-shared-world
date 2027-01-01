"""Smoke tests for the htmx partial endpoints introduced in v1.1.7.

The dashboard's auto-refresh and the GC progress widget both rely on these
fragments. Each test asserts:
  - the route returns 200 (with admin session) or redirects to login (without),
  - the fragment is htmx-armed (carries hx-get on the outer wrapper) so
    the next swap keeps the auto-refresh going,
  - responses are uncached (Cache-Control: no-store) — otherwise the
    browser would serve stale HTML on each tick.
"""
from __future__ import annotations


def _make_admin(server):
    """Create an admin user; return their token so we can sign in via the form."""
    import secrets
    import sqlite3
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
    r = client.post("/admin/login", data={"user_id": user_id, "token": token},
                    follow_redirects=False)
    # Successful login redirects to /admin.
    assert r.status_code in (302, 303), r.get_data(as_text=True)


PARTIAL_ROUTES = (
    "/admin/_partials/dashboard/top",
    "/admin/_partials/dashboard/worlds",
    "/admin/_partials/gc/progress",
)


def test_partials_require_admin(server, client):
    """Unauthenticated requests must redirect to the login page, not leak data."""
    _make_admin(server)  # users table populated -> auth enforced
    for path in PARTIAL_ROUTES:
        r = client.get(path, follow_redirects=False)
        assert r.status_code in (302, 303), f"{path} returned {r.status_code}"
        assert "/admin/login" in r.headers.get("Location", ""), path


def test_partials_render_for_admin(server, client, world):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)

    for path in PARTIAL_ROUTES:
        r = client.get(path)
        assert r.status_code == 200, f"{path}: {r.get_data(as_text=True)[:300]}"
        body = r.get_data(as_text=True)
        # htmx-armed: the outer wrapper must re-fetch itself on the next tick.
        assert f'hx-get="{path}"' in body, f"{path} fragment is not htmx-armed:\n{body[:400]}"
        # Fragments must not be cached or the browser will serve stale HTML.
        assert r.headers.get("Cache-Control") == "no-store", path


def test_dashboard_top_lists_created_world(server, client, world):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    r = client.get("/admin/_partials/dashboard/top")
    assert r.status_code == 200
    body = r.get_data(as_text=True)
    # The headline strip says "1 world" once a world exists.
    assert "<strong>1</strong> world" in body


def test_dashboard_worlds_links_to_detail(server, client, world):
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    r = client.get("/admin/_partials/dashboard/worlds")
    assert r.status_code == 200
    body = r.get_data(as_text=True)
    assert world in body, "worlds table should mention the world_id we created"


def test_gc_progress_idle_is_empty_shell(server, client):
    """When no GC is running the fragment renders only the htmx-armed wrapper."""
    user_id, token = _make_admin(server)
    _sign_in(client, user_id, token)
    r = client.get("/admin/_partials/gc/progress")
    assert r.status_code == 200
    body = r.get_data(as_text=True)
    assert 'id="gc-progress"' in body
    # No visible progress bar while idle.
    assert "gc-progress-bar" not in body
