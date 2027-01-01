"""Who may play a world when their mods or Minecraft version don't match it."""
import pytest

CREATE = {"mods": ["create"], "data_version": 3955, "version": "1.21.1"}
VANILLA = {**CREATE, "mods": []}
NEWER = {**CREATE, "data_version": 4671, "version": "1.21.11"}


class Game:
    """Talks to the server as one player."""

    def __init__(self, client, token, world=None):
        self.client, self.world = client, world
        self.headers = {"Authorization": f"Bearer {token}"}

    def post(self, path, **body):
        return self.client.post(f"/api/worlds/{self.world}/{path}", json=body,
                                headers=self.headers)

    def status(self):
        return self.client.get(f"/api/worlds/{self.world}/status",
                               headers=self.headers).get_json()

    def open(self, game=None, **more):
        r = self.post("lease/acquire", lease_seconds=180, confirms=True,
                      base_version=self.status()["current_version"],
                      **({"game": game} if game else {}), **more)
        if r.status_code == 200:
            self.lease = r.get_json()["lease_token"]
            assert self.post("lease/renew", lease_token=self.lease).status_code == 200
        return r

    def _upload(self, endpoint):
        mh = self.client.post("/api/manifests", data=b'{"format":1,"entries":[]}',
                              headers=self.headers).get_json()["hash"]
        r = self.post(endpoint, lease_token=self.lease, manifest_hash=mh,
                      base_version=self.status()["current_version"])
        assert r.status_code == 200, r.get_data(as_text=True)

    def save(self):
        self._upload("commit")

    def autosave(self):
        self._upload("checkpoint")

    def play(self, game=None):
        assert self.open(game).status_code == 200
        self.save()


@pytest.fixture
def clock(server, monkeypatch):
    class Clock:
        now = 1_900_000_000
    monkeypatch.setattr(server, "now_seconds", lambda: Clock.now)
    return Clock


@pytest.fixture
def players(server, client):
    """The owner, a friend with access, and a server admin."""
    with server.app.app_context():
        db = server.get_db()
        for user in ("owner", "friend", "admin"):
            db.execute("INSERT INTO users (user_id, display_name, auth_secret_hash, is_admin, "
                       "created_at) VALUES (?, ?, ?, ?, 0)",
                       (user, user.title(), server.hash_secret(user), user == "admin"))
        owner, friend, admin = (Game(client, u) for u in ("owner", "friend", "admin"))
        world = client.post("/api/worlds", json={"display_name": "W"},
                            headers=owner.headers).get_json()["world_id"]
        db.execute("INSERT INTO world_acl (world_id, user_id, role) VALUES (?, 'friend', 'player')",
                   (world,))
    for p in (owner, friend, admin):
        p.world = world
    return owner, friend, admin


@pytest.fixture
def dashboard(client, players):
    """Press a button on the world's admin page."""
    def press(action, **form):
        assert client.post("/admin/login", data={"user_id": "admin", "token": "admin"}
                           ).status_code == 302
        csrf = client.get_cookie("csrf")
        r = client.post(f"/admin/worlds/{players[0].world}/{action}",
                        data={**form, "csrf_token": csrf.value})
        assert r.status_code in (200, 302), r.get_data(as_text=True)
    return press


def test_a_friend_without_the_mod_is_refused_and_the_world_stays_free(players):
    owner, friend, _ = players
    owner.play(CREATE)
    r = friend.open(VANILLA)
    assert r.status_code == 412
    assert "create" in r.get_json()["message"]
    assert friend.status()["state"] == "AVAILABLE"
    assert friend.status()["can_change_needs"] is False
    assert friend.status()["needs"] == CREATE
    friend.play(CREATE)


def test_extra_mods_are_allowed_but_not_required_of_others(players):
    owner, friend, _ = players
    owner.play(VANILLA)
    friend.play(CREATE)
    assert owner.status()["needs"] == {**VANILLA, "extra": ["create"]}
    friend.play(VANILLA)
    assert owner.status()["needs"] == VANILLA


@pytest.mark.parametrize("theirs", [NEWER, {**CREATE, "data_version": 3000}])
def test_a_friend_on_another_minecraft_version_is_refused(players, theirs):
    owner, friend, _ = players
    owner.play(CREATE)
    r = friend.open(theirs)
    assert r.status_code == 412
    assert "1.21.1" in r.get_json()["message"]


def test_a_mod_that_does_not_say_what_it_has_changes_nothing(players):
    owner, friend, _ = players
    owner.play(CREATE)
    friend.play()
    owner.play()
    assert owner.status()["needs"] == CREATE


@pytest.mark.parametrize("who", [0, 2])
def test_the_owner_and_admins_can_update_the_world(players, who):
    owner, friend, _ = players
    owner.play(CREATE)
    players[who].play({**NEWER, "mods": []})
    assert friend.open(CREATE).status_code == 412
    friend.play({**NEWER, "mods": []})


def test_an_update_counts_only_once_it_is_saved(players):
    owner, friend, _ = players
    owner.play(CREATE)
    owner.open(NEWER)
    owner.post("lease/release", lease_token=owner.lease)
    friend.play(CREATE)
    assert friend.status()["needs"] == CREATE


def test_unsaved_changes_can_be_uploaded_whatever_is_installed_now(players, clock):
    owner, friend, _ = players
    owner.play(CREATE)
    friend.open(CREATE)
    clock.now += 181
    assert friend.status()["state"] == "DIRTY"
    assert friend.open(VANILLA).status_code == 412  # to play, not to upload
    assert friend.status()["state"] == "DIRTY"
    assert friend.open(NEWER, resumes=True).status_code == 200
    friend.save()
    assert friend.status()["needs"] == CREATE


def test_unsaved_changes_can_be_uploaded_after_an_admin_freed_the_world(players, clock, dashboard):
    owner, friend, _ = players
    owner.play(CREATE)
    friend.open(CREATE)
    clock.now += 181
    friend.status()
    dashboard("clear-recovery")
    assert friend.status()["state"] == "AVAILABLE"
    assert friend.open(VANILLA, resumes=True).status_code == 200


def test_uploading_an_update_that_was_cut_off_keeps_what_it_needs(players, clock):
    owner, *_ = players
    owner.play(CREATE)
    owner.open(NEWER)
    clock.now += 181
    assert owner.status()["state"] == "DIRTY"
    assert owner.open(CREATE, resumes=True).status_code == 200
    owner.save()
    assert owner.status()["needs"] == NEWER


def test_a_promoted_autosave_needs_what_it_was_played_with(players, clock, dashboard):
    owner, *_ = players
    owner.play(VANILLA)
    owner.open(CREATE)
    owner.autosave()
    clock.now += 181
    owner.status()
    dashboard("promote-checkpoint")
    assert owner.status()["current_version"] == 2
    assert owner.status()["needs"] == CREATE


def test_rolling_back_an_update_lets_friends_back_in(players, dashboard):
    owner, friend, _ = players
    owner.play(CREATE)
    owner.play(NEWER)
    assert friend.open(CREATE).status_code == 412
    dashboard("rollback", target_version=1)
    assert friend.status()["current_version"] == 3
    friend.play(CREATE)


def test_worlds_from_before_this_existed_stay_open_to_everyone(players):
    owner, friend, _ = players
    owner.play()
    friend.play()
    friend.play(VANILLA)
    assert friend.status()["needs"] is None
    owner.play(CREATE)
    assert friend.open(VANILLA).status_code == 412


def test_somebody_else_playing_is_the_reason_given_first(players):
    owner, friend, _ = players
    owner.play(CREATE)
    owner.open(CREATE)
    assert friend.open(VANILLA).status_code == 409


def test_everyone_is_the_owner_in_dev_mode(client, world):
    me = Game(client, "", world)
    me.headers = {}
    def acquire(game):
        return me.post("lease/acquire", account="ann", base_version=me.status()["current_version"],
                       game=game).get_json()["lease_token"]
    for game in (CREATE, {**NEWER, "mods": []}):
        me.lease = acquire(game)
        me.save()
        assert me.status()["needs"] == game
    assert me.status()["can_change_needs"] is True
