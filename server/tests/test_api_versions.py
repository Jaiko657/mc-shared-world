"""Old mods keep working with a new server until a world's owner decides
otherwise. See "API versions" in sync_server.py."""
from pathlib import Path

import pytest

from test_world_needs import (  # noqa: F401  (fixtures)
    CREATE, NEWER, VANILLA, clock, dashboard, players)


def new_mod(player, api=2):
    player.headers["X-Shared-World-Api"] = str(api)


def update(player, game=CREATE):
    new_mod(player)
    assert player.open(game, world_api=2).status_code == 200
    player.save()


def test_health_says_which_versions_the_server_speaks(client, server):
    health = client.get("/api/health").get_json()
    assert (health["oldest_api"], health["newest_api"]) == (1, server.NEWEST_API)


def test_old_mods_play_on_until_the_owner_updates_the_world(players):
    owner, friend, _ = players
    new_mod(owner)
    owner.play(CREATE)
    friend.play()
    assert owner.status()["api"] == 1
    update(owner)
    assert owner.status()["api"] == 2
    r = friend.open()
    assert r.status_code == 412
    assert r.get_json()["message"] == "Install Shared World 2.0.0 or newer"
    new_mod(friend)
    friend.play(CREATE)
    assert friend.status()["api"] == 2


def test_the_owner_is_told_who_would_have_to_update(players):
    owner, friend, admin = players
    new_mod(owner)
    friend.play()
    s = owner.status()
    assert (s["api_update"], s["players_to_update"]) == (2, ["Friend"])
    new_mod(friend)
    friend.play(CREATE)
    assert owner.status()["players_to_update"] == []
    assert "api_update" not in friend.status()
    update(owner)
    assert "api_update" not in owner.status()


def test_a_friend_cannot_update_the_world(players):
    owner, friend, _ = players
    owner.play(CREATE)
    new_mod(friend)
    assert friend.open(CREATE, world_api=2).status_code == 200
    friend.save()
    assert friend.status()["api"] == 1


def test_an_update_counts_only_once_it_is_saved(players, clock):
    owner, friend, _ = players
    owner.play(CREATE)
    new_mod(owner)
    owner.open(CREATE, world_api=2)
    owner.post("lease/release", lease_token=owner.lease)
    friend.play()
    # Cut off before it was saved, then saved after all.
    owner.open(CREATE, world_api=2)
    clock.now += 181
    assert owner.status()["api"] == 1
    assert owner.open(CREATE, resumes=True).status_code == 200
    owner.save()
    assert owner.status()["api"] == 2


def test_restoring_an_older_save_lets_old_mods_back_in(players, dashboard):
    owner, friend, _ = players
    owner.play(CREATE)
    update(owner)
    dashboard("rollback", target_version=1)
    friend.play()


def test_a_world_keeps_its_version_when_the_owner_uses_other_mods(players):
    owner, *_ = players
    update(owner)
    owner.play(NEWER)
    assert owner.status()["api"] == 2


def test_the_owner_cannot_play_an_updated_world_with_an_old_mod_either(players):
    owner, *_ = players
    update(owner)
    del owner.headers["X-Shared-World-Api"]
    assert owner.open().status_code == 412


def test_the_first_release_with_version_2_does_not_name_it(players):
    """2.0.0 sends its game, and so can play an updated world."""
    owner, friend, _ = players
    update(owner)
    assert friend.open(VANILLA).status_code == 412
    friend.play(CREATE)


def test_a_world_protected_by_2_0_0_opens_to_old_mods_again(players, server):
    """2.0.0 shut old mods out without asking the owner."""
    owner, friend, _ = players
    owner.play(CREATE)
    with server.app.app_context():
        server.get_db().execute(
            "UPDATE world_versions SET needs_json = json_remove(needs_json, '$.api')")
    assert friend.open(VANILLA).status_code == 412
    friend.play()


@pytest.fixture
def version_3(server, monkeypatch):
    """A server with one more version than this one has."""
    monkeypatch.setattr(server, "API_VERSIONS", {**server.API_VERSIONS, 3: "9.0.0"})
    monkeypatch.setattr(server, "NEWEST_API", 3)
    monkeypatch.setattr(server, "WORLD_APIS", (1, 2, 3))


def test_the_next_version_works_the_same_way(players, version_3):
    owner, friend, _ = players
    update(owner)
    assert "api_update" not in owner.status()  # their mod doesn't know it
    new_mod(owner, 3)
    assert owner.status()["api_update"] == 3
    assert owner.open(CREATE, world_api=3).status_code == 200
    owner.save()
    # A mod that names its version gets to explain it to the player.
    new_mod(friend)
    assert friend.status()["api_mod"] == "9.0.0"
    world, = friend.client.get("/api/worlds", headers=friend.headers).get_json()["worlds"]
    assert (world["api"], world["api_mod"]) == (3, "9.0.0")
    assert friend.open(CREATE).status_code == 412
    # Others are refused before they download it.
    del friend.headers["X-Shared-World-Api"]
    r = friend.client.get(f"/api/worlds/{friend.world}/status", headers=friend.headers)
    assert r.status_code == 412


def test_a_server_that_went_back_to_an_older_release_leaves_newer_worlds_alone(
        players, server, monkeypatch):
    owner, *_ = players
    update(owner)
    monkeypatch.setattr(server, "NEWEST_API", 1)
    r = owner.open(CREATE)
    assert r.status_code == 412 and "server needs updating" in r.get_json()["message"]


def test_support_for_an_old_version_can_be_dropped(players, server, monkeypatch):
    monkeypatch.setattr(server, "OLDEST_API", 2)
    _, friend, _ = players
    r = friend.client.get("/api/worlds", headers=friend.headers)
    assert r.status_code == 412 and "newer Shared World mod" in r.get_json()["message"]
    new_mod(friend)
    assert friend.client.get("/api/worlds", headers=friend.headers).status_code == 200


def test_the_dashboard_shows_who_has_to_update(players, client, dashboard):
    owner, friend, _ = players
    friend.play()
    update(owner)
    dashboard("rollback", target_version=1)  # signs in
    update(owner)
    page = client.get(f"/admin/worlds/{owner.world}").get_data(as_text=True)
    assert "2.0.0 or newer" in page
    assert "needs updating" in page and "up to date" in page


def test_every_older_version_has_a_release_to_test_against(server):
    """CI runs the mods kept in scripts/old-mods against this server."""
    def number(release):
        return tuple(map(int, release.lstrip("v").split(".")))

    old_mods = Path(server.__file__).parents[1] / "scripts" / "old-mods"
    kept = [number(d.name) for d in old_mods.iterdir()]
    # The newest version is covered by the mod in this repository.
    for api in range(server.OLDEST_API, server.NEWEST_API):
        first, next_one = (number(server.API_VERSIONS[v]) for v in (api, api + 1))
        assert any(first <= release < next_one for release in kept), api
