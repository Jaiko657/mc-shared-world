"""Requests that overlap, in every order with up to two forced switches."""
from __future__ import annotations

import argparse
import sqlite3

import pytest

from interleave import Explorer, Player, damage

BUILD = {"region": b"old build", "level": b"shared"}
LATER = 10 * 3600  # longer than GC leaves unused uploads alone


@pytest.fixture
def explorer(server, tmp_path, monkeypatch):
    return Explorer(server, tmp_path, monkeypatch)


def _gc(server):
    db = sqlite3.connect(server.DB_PATH, isolation_level=None)
    db.row_factory = sqlite3.Row
    try:
        server._gc_objects_and_manifests(db)
    finally:
        db.close()


def test_the_explorer_finds_a_lost_update(explorer):
    """Guards the tests below: they prove nothing if switches don't happen."""
    def scenario():
        total = [0]

        def add():
            seen = total[0]
            explorer._point("between read and write")
            total[0] = seen + 1
        return [add, add], lambda: [] if total[0] == 2 else ["lost update"]
    with pytest.raises(AssertionError, match="lost update"):
        explorer.explore(scenario, switches=1)


@pytest.mark.parametrize("what, leftover", [
    ("commit", BUILD),                      # the same manifest is being deleted
    ("commit", {"other": b"old build"}),    # only an object in it is
    ("checkpoint", BUILD),
], ids=["save, same manifest", "save, same object", "autosave"])
def test_reusing_an_old_upload_while_gc_deletes_it(explorer, server, what, leftover):
    def scenario():
        ann = Player(server, "ann")
        world = ann.create_world()
        ann.upload(leftover)
        explorer.clock.now += LATER
        ann.acquire(world)
        result = []
        return ([lambda: result.append(ann.publish(what, world, ann.upload(BUILD))),
                 lambda: _gc(server)],
                lambda: damage(server) + ([] if result == [200] else [f"refused: {result}"]))
    assert explorer.explore(scenario) > 100


def test_only_one_player_gets_the_world(explorer, server):
    def scenario():
        ann, bob = Player(server, "ann"), Player(server, "bob")
        world = ann.create_world()
        result = []
        return ([lambda: result.append(ann.acquire(world)),
                 lambda: result.append(bob.acquire(world))],
                lambda: [] if sorted(result) == [200, 409] else [str(result)])
    assert explorer.explore(scenario) > 10


def test_one_lease_publishes_one_version(explorer, server):
    def scenario():
        ann = Player(server, "ann")
        world = ann.create_world()
        ann.acquire(world)
        one, two = ann.upload({"a": b"1"}), ann.upload({"a": b"2"})
        result = []
        return ([lambda: result.append(ann.publish("commit", world, one)),
                 lambda: result.append(ann.publish("commit", world, two))],
                lambda: damage(server) + ([] if sorted(result) == [200, 409] else [str(result)]))
    assert explorer.explore(scenario) > 10


def test_a_save_after_the_lease_ran_out_is_refused(explorer, server):
    def scenario():
        ann, bob = Player(server, "ann"), Player(server, "bob")
        world = ann.create_world()
        ann.acquire(world)
        build = ann.upload(BUILD)
        explorer.clock.now += 6001
        result = {}
        return ([lambda: result.update(save=ann.publish("commit", world, build)),
                 lambda: result.update(claim=bob.acquire(world))],
                lambda: [] if result == {"save": 409, "claim": 423} else [str(result)])
    assert explorer.explore(scenario) > 10


def test_deleting_a_world_while_someone_claims_it(explorer, server):
    def scenario():
        ann = Player(server, "ann")
        world = ann.create_world()
        build = ann.upload(BUILD)
        result = {}

        def delete():
            with server.app.test_request_context(
                    "/", method="POST", data={"confirm_name": "W"}):
                server.g.admin_user = {"user_id": "admin"}
                server.admin_delete_world.__wrapped__(world)

        def play():
            result["claim"] = ann.acquire(world)
            result["save"] = ann.publish("commit", world, build) if ann.token else None

        def check():
            db = sqlite3.connect(server.DB_PATH)
            worlds, versions = (db.execute(f"SELECT COUNT(*) FROM {t}").fetchone()[0]
                                for t in ("worlds", "world_versions"))
            db.close()
            problems = damage(server)
            if result["claim"] == 200 and result["save"] != 200:
                problems.append(f"deleted under the player who had claimed it: {result}")
            if versions and not worlds:
                problems.append("a version was left behind")
            return problems
        return [delete, play], check
    assert explorer.explore(scenario) > 10


def test_a_backup_during_a_save_and_gc_is_complete(explorer, server, tmp_path, monkeypatch):
    monkeypatch.setattr(server, "RETAIN_VERSIONS", 1)
    copy = server.shutil.copy2

    def copy2(source, target):
        explorer._point("copy " + str(source)[-64:][:12])
        return copy(source, target)
    monkeypatch.setattr(server.shutil, "copy2", copy2)

    def scenario():
        ann = Player(server, "ann")
        world = ann.create_world()
        ann.acquire(world)
        assert ann.save(world, {"region": b"first"}) == 200
        ann.acquire(world)
        build = ann.upload({"region": b"second"})
        explorer.clock.now += LATER
        ann.http.post(f"/api/worlds/{world}/lease/release", json={"lease_token": ann.token})
        ann.acquire(world)
        ann.upload({"region": b"second"})
        target = server.DATA_DIR / "backup"
        result = []

        def save():
            assert ann.publish("commit", world, build, base=1) == 200
            _gc(server)
        return ([lambda: result.append(server._cli_backup(
                     argparse.Namespace(dest=str(target), force=False))), save],
                lambda: damage(server, target) + ([] if result == [0] else ["failed"]))
    assert explorer.explore(scenario) > 100
