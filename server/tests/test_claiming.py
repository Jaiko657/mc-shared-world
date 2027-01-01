"""Claiming a world: what the server does with requests that come too late, or
from a client that never opens the world."""
import pytest


@pytest.fixture
def clock(server, monkeypatch):
    class Clock:
        now = 1_900_000_000
    monkeypatch.setattr(server, "now_seconds", lambda: Clock.now)
    return Clock


def _acquire(client, world, account="ann", **more):
    return client.post(f"/api/worlds/{world}/lease/acquire", json={
        "account": account, "display_name": account.title(), "lease_seconds": 180, **more})


def _check_in(client, world, token):
    return client.post(f"/api/worlds/{world}/lease/renew", json={"lease_token": token})


def _publish(client, world, base):
    token = _acquire(client, world, base_version=base).get_json()["lease_token"]
    mh = client.post("/api/manifests", data=b'{"format":1,"entries":[]}').get_json()["hash"]
    assert client.post(f"/api/worlds/{world}/commit", json={
        "lease_token": token, "base_version": base, "manifest_hash": mh}).status_code == 200


def _state(client, world):
    return client.get(f"/api/worlds/{world}/status").get_json()["state"]


def test_an_outdated_copy_cannot_be_played(client, world):
    _publish(client, world, 0)
    r = _acquire(client, world, "ben", base_version=0)
    assert r.status_code == 409
    assert _state(client, world) == "AVAILABLE"
    assert _acquire(client, world, "ben", base_version=1).status_code == 200


def test_a_world_that_was_never_opened_frees_itself(client, world, clock):
    assert _acquire(client, world, confirms=True).status_code == 200
    clock.now += 181
    assert _state(client, world) == "AVAILABLE"
    assert _acquire(client, world, "ben").status_code == 200


def test_a_world_that_was_opened_waits_for_its_player(client, world, clock):
    token = _acquire(client, world, confirms=True).get_json()["lease_token"]
    assert _check_in(client, world, token).status_code == 200
    clock.now += 181
    assert _state(client, world) == "DIRTY"
    assert _acquire(client, world, "ben").status_code == 423


def test_a_client_that_does_not_promise_to_check_in_is_waited_for(client, world, clock):
    _acquire(client, world)
    clock.now += 181
    assert _state(client, world) == "DIRTY"


@pytest.mark.parametrize("expired", [False, True])
def test_reopening_after_a_crash_keeps_the_world_waiting(client, world, clock, expired):
    """The second claim is never followed by a check-in, but the first session
    left changes behind."""
    token = _acquire(client, world, confirms=True).get_json()["lease_token"]
    _check_in(client, world, token)
    if expired:
        clock.now += 181
        assert _state(client, world) == "DIRTY"
    assert _acquire(client, world, confirms=True).status_code == 200
    clock.now += 181
    assert _state(client, world) == "DIRTY"


def test_an_overtaken_request_does_not_end_the_session(client, world):
    token = _acquire(client, world, requested_at_ms=2000).get_json()["lease_token"]
    assert _acquire(client, world, requested_at_ms=1000).status_code == 409
    assert _check_in(client, world, token).status_code == 200
    # Starting the game again does replace the lease.
    assert _acquire(client, world, requested_at_ms=3000).status_code == 200
    assert _check_in(client, world, token).status_code == 409


def test_status_says_which_old_versions_were_deleted(server, client, world):
    def oldest():
        return client.get(f"/api/worlds/{world}/status").get_json()["oldest_version"]

    assert oldest() is None
    for base in range(4):
        _publish(client, world, base)
    assert oldest() == 1
    with server.app.app_context():
        server.get_db().execute("UPDATE world_versions SET pinned = 1 WHERE version = 1")
        server._prune_old_versions(world, 2)
    assert oldest() == 3
