"""End-to-end backup/restore: create world + objects + ACL → snapshot →
wipe DATA_DIR → restore → original API observations are reproducible."""
from __future__ import annotations

import argparse
import hashlib
import json
import sqlite3 as _sq

import pytest


def _sha256(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def _put(client, body):
    h = _sha256(body)
    r = client.put(f"/api/objects/{h}", data=body)
    assert r.status_code == 200
    return h


def _canonical_manifest(entries):
    items = sorted(entries, key=lambda e: e[0])
    payload = {"format": 1, "entries": [
        {"path": p, "hash": _sha256(body), "size": len(body)} for p, body in items
    ]}
    raw = json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    return raw, _sha256(raw)


def _commit_world(client, world):
    """Drive a world from v0 to v1 via the full flow."""
    body = b"hello backup world"
    h = _put(client, body)
    raw, mh = _canonical_manifest([("level.dat", body)])
    client.post("/api/manifests", data=raw, content_type="application/json")
    grant = client.post(f"/api/worlds/{world}/lease/acquire",
                        json={"account": "matt", "display_name": "Matt",
                              "base_version": 0}).get_json()
    r = client.post(f"/api/worlds/{world}/commit",
                    json={"lease_token": grant["lease_token"],
                          "base_version": 0, "manifest_hash": mh})
    assert r.status_code == 200
    return mh, h


def test_backup_and_restore_round_trip(server, client, world, tmp_path):
    mh, obj_hash = _commit_world(client, world)
    pre_status = client.get(f"/api/worlds/{world}/status").get_json()

    # 1. Snapshot.
    args = argparse.Namespace(dest=str(tmp_path / "snap"), force=False)
    assert server._cli_backup(args) == 0
    snap = tmp_path / "snap"
    assert (snap / "shared_world.sqlite").exists()
    assert (snap / "MANIFEST.json").exists()
    meta = json.loads((snap / "MANIFEST.json").read_text())
    assert meta["format"] == 1
    assert meta["object_file_count"] >= 1
    assert meta["manifest_file_count"] >= 1

    # 2. Mutate the live data so we can prove restore reverts it.
    #    Add an extra object that should NOT be there after restore.
    extra = _put(client, b"this should be gone after restore")
    assert (server.OBJECTS_DIR / extra[:2] / extra).exists()

    # 3. Restore with --force (overwrites in place). On Windows the test
    #    client's open SQLite connection holds a lock; --force tells
    #    restore to proceed despite the WAL sidecar being present, and
    #    shutil.copy2 will replace the file via its rename path.
    args = argparse.Namespace(source=str(snap), force=True)
    assert server._cli_restore(args) == 0

    # 4. Open a fresh DB connection (the test client's cached one
    #    points at the pre-restore file). Verify same observable state.
    db = _sq.connect(server.DB_PATH); db.row_factory = _sq.Row
    row = db.execute("SELECT current_version, current_manifest_hash, state "
                     "  FROM worlds WHERE world_id = ?", (world,)).fetchone()
    assert row is not None
    assert row["current_version"] == pre_status["current_version"]
    assert row["current_manifest_hash"] == pre_status["current_manifest_hash"]
    assert row["state"] == pre_status["state"]

    # Object + manifest files are physically back.
    assert (server.OBJECTS_DIR / obj_hash[:2] / obj_hash).exists()
    assert (server.MANIFESTS_DIR / mh[:2] / f"{mh}.json").exists()
    # The extra object added between backup and restore is gone.
    assert not (server.OBJECTS_DIR / extra[:2] / extra).exists()


def test_backup_refuses_overwrite_without_force(server, tmp_path):
    dest = tmp_path / "snap"
    dest.mkdir()
    (dest / "placeholder").write_text("don't delete me")
    args = argparse.Namespace(dest=str(dest), force=False)
    assert server._cli_backup(args) == 1
    assert (dest / "placeholder").exists()


def test_restore_refuses_non_backup_directory(server, tmp_path):
    bogus = tmp_path / "not-a-backup"
    bogus.mkdir()
    (bogus / "shared_world.sqlite").write_bytes(b"")
    # No MANIFEST.json — restore refuses.
    args = argparse.Namespace(source=str(bogus), force=False)
    assert server._cli_restore(args) == 1


def test_restore_refuses_non_empty_data_dir_without_force(server, tmp_path, client, world):
    # Make a backup so we have something valid to point at.
    _commit_world(client, world)
    args = argparse.Namespace(dest=str(tmp_path / "snap"), force=False)
    server._cli_backup(args)
    # DATA_DIR has live data → refuse without --force.
    args = argparse.Namespace(source=str(tmp_path / "snap"), force=False)
    assert server._cli_restore(args) == 1
