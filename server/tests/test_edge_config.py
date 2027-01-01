"""The public Caddy site forwards a fixed list of paths (deploy/Caddyfile).

Every route the server has must be deliberately public or deliberately not,
so a new endpoint can neither leak to the internet nor be forgotten there.
"""
from __future__ import annotations

import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
CADDYFILE = (ROOT / "deploy/Caddyfile").read_text(encoding="utf-8")
PLAYER = re.compile(
    re.search(r'@player vars_regexp \{http\.request\.uri\} "(.+)"', CADDYFILE)[1])

# API routes the mod never calls. Add a new route here or to @player.
NOT_PUBLIC = {
    "/api/admin/audit-events",
    "/api/admin/storage",
    "/api/worlds/<world_id>/manifest",
    "/api/worlds/<world_id>/versions",
}


def test_every_route_is_public_or_not_on_purpose(server):
    routes = {r.rule for r in server.app.url_map.iter_rules()}
    assert NOT_PUBLIC <= routes
    for rule in routes:
        path = rule.replace("<hash_hex>", "0a" * 32)
        path = re.sub(r"<[^>]+>", "Ab-_9", path)
        expected = rule.startswith("/api/") and rule not in NOT_PUBLIC
        assert bool(PLAYER.match(path)) == expected, rule


def test_the_mod_only_calls_public_paths():
    source = (ROOT / "mod/shared-world-core/src/main/java/com/sharedworld/core/SyncClient.java"
              ).read_text(encoding="utf-8")
    # Such as "/api/worlds/" + worldId + "/status". The names stand for ids.
    calls = re.findall(r'"/api/[^"]*"(?:\s*\+\s*(?:\w+|"[^"]*"))*', source)
    paths = {re.sub(r'\s*\+\s*|"', "", re.sub(r"\+\s*\w+", "+ 0a", c)) for c in calls}
    assert {"/api/health", "/api/worlds/0a/status", "/api/manifests/0a"} <= paths
    assert source.count('"/api/') == len(calls)
    for path in paths:
        assert PLAYER.match(path), f"the mod calls {path}, which players can't reach"


def test_disguised_paths_are_not_public():
    for path in ("/API/admin/storage", "/api//admin/storage", "/api/%61dmin/storage",
                 "/api/worlds/../admin/storage", "/api/worlds/x/status/../../../admin/storage",
                 "/api/worlds/x%2f..%2f..%2fadmin/status", "/api/health/", "/api/healthz",
                 "/api/admin/storage?/api/health", "//api/health"):
        assert not PLAYER.match(path), path
