"""Test fixtures for the Shared World sync server.

Each test gets a fresh temporary DATA_DIR so the SQLite DB, object store,
manifests, and version zips are isolated. The server module is reimported
under the new env var so module-level globals (DATA_DIR, DB_PATH, …) point
into the temp tree.
"""
from __future__ import annotations

import importlib
import os
import sys
from pathlib import Path

import pytest

from rust_server import BINARY, RustServer


@pytest.fixture
def server(tmp_path, monkeypatch):
    """Yields a freshly-imported sync_server module pointed at a temp data dir."""
    monkeypatch.setenv("SHARED_WORLD_DATA", str(tmp_path))
    # Disable post-commit background GC during tests. Otherwise the daemon
    # thread holds _GC_RUNNING_LOCK (non-blocking by design) and any test
    # that calls _gc_objects_and_manifests() directly gets back
    # {"skipped": True} instead of actually sweeping — the orphan-manifest
    # test was racing on this.
    monkeypatch.setenv("SHARED_WORLD_AUTO_GC", "0")
    # Make sure the server module is loaded freshly with the temp env var.
    if BINARY:
        rust = RustServer(tmp_path)
        monkeypatch.setitem(sys.modules, "sync_server", rust)
        yield rust
        rust.stop()
        return
    sys.modules.pop("sync_server", None)
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
    import sync_server  # noqa: E402
    importlib.reload(sync_server)
    sync_server.ensure_storage()
    sync_server.init_db()
    sync_server.app.config["TESTING"] = True
    yield sync_server


@pytest.fixture
def client(server):
    """Flask test client. Dev mode (no users registered) so requests are anon."""
    with server.app.test_client() as c:
        yield c


@pytest.fixture
def world(server, client):
    """Create a world and return its id."""
    r = client.post("/api/worlds", json={"display_name": "TestWorld"})
    assert r.status_code == 200, r.get_data(as_text=True)
    return r.get_json()["world_id"]
