"""Sends the same random requests to the Python and the Rust server, at the same
made-up times, and compares every answer and the data they end up with.

To repeat a failure, set SAME_ANSWERS_SEED to the seed in its message. To look
for rarer differences, set SAME_ANSWERS_ROUNDS to more than 6.
"""
from __future__ import annotations

import gzip
import hashlib
import html
import json
import os
import random
import re
import sqlite3
import sys

import pytest

from rust_server import BINARY, SERVER_DIR, RustServer

pytestmark = pytest.mark.skipif(not BINARY, reason="needs SHARED_WORLD_SERVER_BIN")

SET_CLOCK = SERVER_DIR.parent / "mod/shared-world-core/src/test/python/server_with_set_clock.py"
USERS = ("ann", "ben", "admin")
TESTER = {"Authorization": "Bearer tester"}  # sets the clock and runs cleanup
# Python takes any empty value for a missing one, such as {} for a number.
ODD = (None, True, 0, 1, -1, 7, 2.5, 10 ** 12, "", "x", "5", " 7 ", ["a"], {"a": 1},
       "ä\U0001f600", "0a" * 32, "0A" * 32)


def sha(body: bytes) -> str:
    return hashlib.sha256(body).hexdigest()


def parsed(value):
    """Also reads JSON inside of strings. The servers space it differently."""
    if isinstance(value, dict):
        return {k: parsed(v) for k, v in value.items()}
    if isinstance(value, list):
        return [parsed(v) for v in value]
    if isinstance(value, str) and value[:1] in ("{", "["):
        try:
            return json.loads(value)
        except ValueError:
            pass
    return value


def first_difference(python, rust, where=""):
    if type(python) is type(rust) and isinstance(python, (dict, list)) and len(python) == len(rust):
        for key in python if isinstance(python, dict) else range(len(python)):
            if key not in rust if isinstance(rust, dict) else False:
                break
            if python[key] != rust[key]:
                return first_difference(python[key], rust[key], f"{where}[{key!r}]")
    return f"{where}: Python {python!r}, Rust {rust!r}"


class Pair:
    """Both servers. Whatever each makes up, such as ids and tokens, gets one
    name in requests and answers, so that the rest can be compared."""

    def __init__(self, tmp_path, now):
        self.now, self.log = now, []
        self.servers = []
        for name, program in (("python", [sys.executable, str(SET_CLOCK)]), ("rust", [BINARY])):
            server = RustServer(tmp_path / name, program)
            server._settings = {"SHARED_WORLD_DATA": str(tmp_path / name), "TEST_CLOCK": str(now),
                                "SHARED_WORLD_RETAIN_VERSIONS": "3", "SHARED_WORLD_PROFILE": "standard",
                                "SHARED_WORLD_PROFILER": "off", "SHARED_WORLD_AUTO_GC": "0"}
            server.now_seconds = lambda: self.now
            server.start()
            self.servers.append(server)
        self.clients = [s.app.test_client() for s in self.servers]
        self.names: list[dict[str, str]] = [{}, {}]
        self.learn("data", [str(s.DATA_DIR) for s in self.servers])

    def learn(self, kind, values):
        """These two mean the same. Returns their name."""
        name = f"<{kind}{len(self.names[0])}>"
        for names, value in zip(self.names, values):
            names[name] = value
        return name

    def fill_in(self, i, value):
        if isinstance(value, str):
            return re.sub(r"<[a-z_]+\d+>", lambda m: self.names[i].get(m[0], m[0]), value)
        if isinstance(value, list):
            return [self.fill_in(i, v) for v in value]
        if isinstance(value, dict):
            return {k: self.fill_in(i, v) for k, v in value.items()}
        return value

    def take_out(self, i, text):
        for name, value in self.names[i].items():
            text = re.sub(rf"(?<![\w-]){re.escape(value)}(?![\w-])", name, text)
        return text

    def send(self, method, path, odd=False, **kw):
        self.log.append(f"{self.now} {method} {path} {str(kw)[:300]}")
        answers = [c.open(self.fill_in(i, path), method, **{k: self.fill_in(i, v) for k, v in kw.items()})
                   for i, c in enumerate(self.clients)]
        python, rust = answers
        if python.status_code == 500 and rust.status_code < 500:
            return {}  # Nonsense that the Python server doesn't check for.
        if odd and rust.status_code == 400:
            # Refused for another reason, or the other ignores it.
            assert python.status_code >= 400 or path.endswith(("_changes", "missing", "_fetch"))
            return {}
        assert rust.status_code == python.status_code, (python.data[:500], rust.data[:500])
        if python.status_code == 302:
            to = [self.take_out(i, r.headers["Location"]) for i, r in enumerate(answers)]
            assert to[1] == to[0]
            return {}
        kinds = [r.data and r.headers.get("Content-Type", "").split(";")[0] for r in answers]
        assert kinds[0] == kinds[1]
        for header in ("HX-Redirect", "Content-Encoding", "HX-Trigger"):
            values = [self.take_out(i, r.headers.get(header, "")) for i, r in enumerate(answers)]
            if header == "HX-Trigger":
                values = [json.loads(v or "{}") for v in values]
            assert values[0] == values[1], header
        if kinds[0] == "application/json":
            bodies = [r.get_json() for r in answers]
            for key in ("world_id", "lease_token", "code"):
                if isinstance(bodies[0], dict) and key in bodies[0] and key in bodies[1] \
                        and bodies[0][key] not in self.names[0].values():
                    self.learn(key, [b[key] for b in bodies])
            texts = [parsed(json.loads(self.take_out(i, json.dumps(b)))) for i, b in enumerate(bodies)]
            for body in texts:
                if python.status_code >= 400:
                    body.pop("message", None)
                if isinstance(body, dict) and "lease_token_hash" in body:
                    body["lease_token_hash"] = bool(body["lease_token_hash"])
            if path == "/api/admin/storage":
                # Remembered for some seconds, so the numbers differ.
                texts[0].pop("versions_bytes", None)
                texts = [sorted(body) for body in texts]
            elif path.startswith("/api/admin/audit-events") and python.status_code == 200:
                # Worlds have random ids, so what happens to several at once has no order.
                texts = [sorted(json.dumps({**event, "event_id": 0}, sort_keys=True) for event in body["events"]) for body in texts]
            assert texts[1] == texts[0], first_difference(*texts)
            return texts[0]
        if kinds[0] == "text/html":
            pages = [self.page(i, r.get_data(as_text=True)) for i, r in enumerate(answers)]
            assert pages[1].split("<") == pages[0].split("<")
            return pages[0]
        assert rust.data == python.data
        return python.data

    def page(self, i, text):
        """The page's words and links, without what has to differ."""
        code = re.search(r'class="[^"]*invite-code[^"]*"[^>]*>\s*([^<\s]+)', text)
        text = self.take_out(i, text)
        text = text.replace("python sync_server.py", "shared-world-server")
        # How long requests took, and which machine and folder this is.
        text = re.sub(r"(?s)<section[^>]*>(?:(?!</section>).)*?(Slowest|Per-route|perf)(?:(?!</section>).)*</section>", "", text)
        text = re.sub(r"[^\s<>]*/(python|rust)\b", "DATA", text)
        text = re.sub(r'(csrf_token" value|X-CSRF-Token&#34;: &#34;|X-CSRF-Token":\s*)[^\s>]*', r"\1", text)
        # The Python server keeps every message until a page shows them.
        text = re.sub(r'(?s)(<div class="flash [^<]*</div>\s*)+(?=<div class="flash )', "", text)
        text = re.sub(r'name="code_hash" value="\w+"', "", text)
        text = re.sub(r"(\\u[0-9a-f]{4})+", lambda m: json.loads(f'"{m[0]}"'), text)
        # Python puts spaces in JSON.
        # The Python server remembers these for some seconds.
        text = re.sub(r"(?s)<strong>[\d.]+</strong> MiB live.*?dedup<", "", text)
        text = re.sub(r'(?s)<div class="card[ \w]*">\s*<div class="card-label">Live on disk.*?</section>', "", text)
        # Worlds have random ids, so equal ones on a list have no order.
        text = "".join(sorted(re.split(r'(?=<tr>|<a class="live-row")', text)))
        return re.sub(r"\s+", " ", re.sub(r'(": |", |\d, "|[\]}el], ")', lambda m: m[0].replace(" ", ""), html.unescape(text)))

    def stop(self):
        for server in self.servers:
            server.stop()


class Game:
    def __init__(self, pair: Pair, rnd: random.Random, users: bool):
        self.pair, self.rnd, self.users = pair, rnd, users
        self.worlds, self.leases, self.invites = ["nowhere"], {}, ["00000", "x"]
        self.blobs = [b"block %d" % i * rnd.randrange(1, 400) for i in range(25)]
        self.manifests, self.raw = ["00" * 32], {}
        self.versions = {}
        if users:
            for server in pair.servers:
                server._as_user = TESTER
                with sqlite3.connect(server._database) as db:
                    for user in (*USERS, "tester"):
                        db.execute("INSERT INTO users (user_id, display_name, auth_secret_hash, is_admin, created_at)"
                                   " VALUES (?, ?, ?, ?, 0)", (user, user.title() + " <&'\">", sha(user.encode()),
                                                              user == "admin"))
                db.close()
            self.sign_in()

    def sign_in(self):
        self.signed_in = self.pair.now
        self.pair.send("POST", "/admin/login", data={"user_id": "admin", "token": "admin"})
        self.seen()

    def seen(self):
        """Only the Python server asks who sets its clock, and notes the time."""
        if self.users:
            self.pair.send("GET", "/api/worlds", headers=TESTER)

    def call(self, method, path, body=None, user=None, odd=True, maybe_refused=False, **kw):
        rnd = self.rnd
        if isinstance(body, dict) and odd and rnd.random() < .12:
            # Something that no mod sends.
            body = dict(body)
            key = rnd.choice([*body, "world_api", "ttl_seconds"])
            body[key] = rnd.choice(ODD)
            if key == "base_version" and isinstance(body[key], bool):
                body[key] = None  # To Python, False is 0.
            if key in ("account", "display_name", "code"):
                body[key] = str(body[key])  # The Python server takes or trips over a number.
            maybe_refused = True
        if body is not None:
            kw["json"] = body
        headers = dict(kw.pop("headers", {}))
        if self.users:
            user = user or rnd.choice(USERS)
            if rnd.random() < .97:
                headers["Authorization"] = f"Bearer {user if rnd.random() < .97 else 'wrong'}"
        answer = self.pair.send(method, path, odd=maybe_refused, headers=headers, **kw)
        if maybe_refused and path.startswith("/api/worlds/"):
            # One may have refused before it noticed that a lease ran out.
            self.pair.send("GET", re.match("/api/worlds/[^/]+", path)[0] + "/status", headers=headers)
        return answer

    def manifest(self):
        rnd = self.rnd
        entries = []
        for path in sorted(rnd.sample(["level.dat", "data/raids.dat", "playerdata/ä.dat", "icon.png", "a/b/c"], rnd.randrange(4))):
            blob = rnd.choice(self.blobs)
            entries.append({"path": path, "hash": sha(blob), "size": len(blob)})
        for x in range(rnd.randrange(3)):
            slots = sorted(rnd.sample(range(1024), rnd.randrange(1, 12)))
            chunks = []
            for slot in slots:
                blob = rnd.choice(self.blobs)
                chunks.append({"x": slot % 32, "z": slot // 32, "h": sha(blob), "s": len(blob), "t": rnd.randrange(9)})
            entries.append({"path": f"region/r.{x}.0.mca", "kind": "region", "chunks": chunks})
        return {"format": 1, "entries": entries}

    def step(self):
        rnd, call = self.rnd, self.call
        world = rnd.choice(self.worlds[-3:])
        at = f"/api/worlds/{world}"
        user = rnd.choice(USERS)
        lease = self.leases.get(world, "none") if rnd.random() < .95 else "wrong"
        base = self.versions.get(world, 0) if rnd.random() < .95 else rnd.randrange(5)
        what = rnd.choices(
            ["time", "create", "look", "acquire", "renew", "release", "publish", "discard", "invite", "redeem",
             "upload", "missing", "fetch", "manifest", "changes", "garbage", "gc", "admin", "admin page"],
            [6, 2, 12, 12, 8, 3, 16, 2, 3, 3, 12, 4, 4, 14, 8, 5, 2, 10, 8])[0]
        if what == "time":
            self.pair.now += rnd.choice([1, 20, 200, 4000, 90000, 800000])
            self.seen()
            if self.users and self.pair.now - self.signed_in >= 24 * 3600:
                self.sign_in()
        elif what == "create":
            r = call("POST", "/api/worlds", {"display_name": rnd.choice(["Home", "Ä <b>", "  spaces ", "x" * 300]) + str(len(self.worlds)),
                                             **rnd.choice([{}, {"dirty_max_seconds": 500}])}, user)
            if "world_id" in r:
                self.worlds.append(r["world_id"])
        elif what == "look":
            path = rnd.choice(["/api/worlds", at + "/status", at + "/manifest", at + "/versions",
                               "/api/admin/storage", "/api/admin/audit-events?limit=1000",
                               "/api/health", "/api/nothing", "/api/worlds/", at])
            r = call("GET", path)
            if path.endswith("/status") and "current_version" in r:
                self.versions[world] = r["current_version"]
        elif what == "acquire":
            game = {"mods": rnd.sample(["create", "Jei", "sodium"], rnd.randrange(3)),
                    "data_version": rnd.choice([3955, 4671]), "version": rnd.choice(["1.21.1", "1.21.11"]),
                    **rnd.choice([{}, {"api": 2}, {"api": 1}, {"mod": "2.0.0", "api": 2}])}
            if rnd.random() < .1:
                game[rnd.choice([k for k in game if k != "version"])] = rnd.choice(ODD)
            body = {"account": user, "display_name": user.title(), "base_version": base, "lease_seconds": 180,
                    "heartbeat_interval_seconds": rnd.choice([5, 30, 60]), "confirms": rnd.random() < .5}
            body |= rnd.choice([{}, {"game": game}, {"game": game, "world_api": 2}])
            body |= rnd.choice([{}, {}, {"resumes": True}, {"requested_at_ms": rnd.randrange(100)}])
            r = call("POST", at + "/lease/acquire", body, user)
            if "lease_token" in r:
                self.leases[world] = r["lease_token"]
        elif what in ("renew", "release"):
            extra = rnd.choice([{}, {"delete_if_empty": True}]) if what == "release" else {}
            headers = {}
            body = {"lease_token": lease, **extra}
            if rnd.random() < .1:
                headers, body = {"X-Lease-Token": lease}, extra
            call("POST", f"{at}/lease/{what}", body, headers=headers)
        elif what == "publish":
            kind = rnd.choice(["commit", "commit", "checkpoint"])
            body = {"lease_token": lease, "base_version": base, "manifest_hash": rnd.choice(self.manifests[-4:])}
            body |= rnd.choice([{}, {"mod_set": ["Create", "jei", "jei"]}])
            r = call("POST", f"{at}/{kind}", body)
            if "version" in r:
                self.versions[world] = r["version"]
        elif what == "discard":
            call("POST", at + "/recovery/discard", {"account": user}, user)
        elif what == "invite":
            r = call("POST", at + "/invites", rnd.choice([{}, {"ttl_seconds": 100}]))
            if "code" in r:
                self.invites.append(r["code"])
        elif what == "redeem":
            code = rnd.choice(self.invites[-4:])
            call("POST", "/api/invites/redeem", {"code": rnd.choice([code, f" {code} "])})
        elif what == "upload":
            some = rnd.sample(self.blobs, rnd.randrange(1, 9))
            if rnd.random() < .3:
                h = sha(some[0]) if rnd.random() < .9 else "11" * 32
                call("PUT", f"/api/objects/{h}", data=some[0])
            else:
                body = b"".join(hashlib.sha256(b).digest() + len(b).to_bytes(8, "big") + b for b in some)
                if rnd.random() < .1:
                    body = body[:rnd.randrange(len(body))] + rnd.choice([b"", b"zz"])
                call("POST", "/api/objects/_batch", data=body)
        elif what in ("missing", "fetch"):
            hashes = [sha(b) for b in rnd.sample(self.blobs, rnd.randrange(8))]
            if rnd.random() < .1:
                hashes.append(rnd.choice(ODD))
            if rnd.random() < .2 and hashes:
                call("GET", f"/api/objects/{hashes[0]}")
            call("POST", "/api/objects/" + ("missing" if what == "missing" else "_fetch"), {"hashes": hashes})
        elif what == "manifest":
            raw = json.dumps(self.manifest(), separators=(",", ":"), ensure_ascii=False).encode()
            if rnd.random() < .1:
                at = rnd.randrange(len(raw))
                raw = raw[:at] + rnd.choice([b"", b"0", b'"', b"}", b"-", b"[", b"\xff"]) + raw[at + 1:]
            headers = {}
            sent = raw
            if rnd.random() < .5:
                headers, sent = {"Content-Encoding": "gzip"}, gzip.compress(raw)
            r = call("POST", "/api/manifests", data=sent, headers=headers)
            if "missing" in r and rnd.random() < .8:
                need = [b for b in self.blobs if sha(b) in r["missing"]]
                call("POST", "/api/objects/_batch", data=b"".join(
                    hashlib.sha256(b).digest() + len(b).to_bytes(8, "big") + b for b in need))
                r = call("POST", "/api/manifests", data=sent, headers=headers)
            if "hash" in r:
                self.manifests.append(r["hash"])
                self.raw[r["hash"]] = raw
            h = rnd.choice(self.manifests[-4:])
            call("GET", f"/api/manifests/{h}", headers=rnd.choice([{}, {"Accept-Encoding": "gzip"}]))
        elif what == "changes" and self.raw:
            self.changes()
        elif what == "garbage":
            path = rnd.choice(["/api/worlds", at + "/lease/acquire", at + "/commit", "/api/objects/missing",
                               "/api/objects/_fetch", "/api/objects/_batch", "/api/manifests",
                               "/api/manifests/_changes", "/api/invites/redeem"])
            call("POST", path, data=rnd.choice([b"", b"null", b"3", b'"x"', b"{", b"{}", b"\xff\xfe", b"[1]", b" {} "]),
                 content_type=rnd.choice(["application/json", "text/plain"]), maybe_refused=True)
        elif what == "gc":
            for server in self.pair.servers:
                server.request("POST", "/_test/gc", headers=server._as_user)
            self.seen()
        elif what == "admin" and self.users:
            self.admin(world)
        elif what == "admin page" and self.users:
            self.pair.send("GET", rnd.choice([
                "/admin/", f"/admin/worlds/{world}", f"/admin/worlds/{world}/_partials/content", "/admin/users",
                "/admin/_partials/users", "/admin/events", "/admin/events?system=1&page=2", "/admin/_partials/events?page=x1",
                "/admin/_partials/dashboard/worlds", "/admin/login", "/admin/worlds/x/y"]))

    def changes(self):
        rnd = self.rnd
        base_hash = rnd.choice(list(self.raw)[-4:])
        base = json.loads(self.raw[base_hash])
        after, entries, removed = [], [], []
        for entry in base["entries"]:
            if rnd.random() < .2:
                removed.append(entry["path"])
                continue
            if "chunks" in entry and rnd.random() < .7:
                slots = {c["z"] * 32 + c["x"]: c for c in entry["chunks"]}
                gone = rnd.sample(list(slots), rnd.randrange(len(slots)))
                for slot in gone:
                    del slots[slot]
                new = []
                for slot in rnd.sample(range(1024), rnd.randrange(1, 5)):
                    blob = rnd.choice(self.blobs)
                    slots[slot] = {"x": slot % 32, "z": slot // 32, "h": sha(blob), "s": len(blob), "t": 3}
                    new.append(slots[slot])
                gone = [s for s in gone if s not in slots]
                entries.append({**entry, "chunks": new, "gone": gone})
                entry = {**entry, "chunks": [slots[s] for s in sorted(slots)]}
            after.append(entry)
        raw = json.dumps({**base, "entries": after}, separators=(",", ":"), ensure_ascii=False).encode()
        body = {"base": base_hash, "hash": sha(raw), "entries": entries, "removed": removed}
        odd = rnd.random() < .2
        if odd and rnd.random() < .5:
            body[rnd.choice(list(body))] = rnd.choice([v for v in ODD if v])
        elif odd and entries:
            entries[0][rnd.choice(list(entries[0]))] = rnd.choice(ODD)
        r = self.call("POST", "/api/manifests/_changes", body, odd=False, maybe_refused=odd)
        if "hash" not in r:
            r = self.call("POST", "/api/manifests", data=raw)  # like the mod
        if "hash" in r:
            self.manifests.append(r["hash"])
            self.raw[r["hash"]] = raw

    def admin(self, world):
        rnd = self.rnd
        at = f"/admin/worlds/{world}"
        version = rnd.randrange(6)
        path, form = rnd.choice([
            (at + "/release-lease", {}), (at + "/rollback", {"target_version": rnd.choice([version, "", "x", -1])}),
            (at + "/promote-checkpoint", {}), (at + "/clear-recovery", {}),
            (at + "/acl/grant", {"user_id": rnd.choice([*USERS, "", "nobody", "zoe"])}),
            (at + "/acl/revoke", {"user_id": rnd.choice([*USERS, "", "nobody"])}),
            (at + f"/versions/{version}/pin", {}), (at + f"/versions/{version}/unpin", {}),
            (at + "/invites/revoke", {"code_hash": rnd.choice(["", "x"])}),
            (at + "/delete", {"confirm_name": rnd.choice(["Home", "Ä <b>", "", "spaces "]) + str(self.worlds.index(world))}),
            ("/admin/users/new", {"user_id": "", "display_name": "x"}),
            ("/admin/users/ben/admin", {"grant": rnd.choice(["1", "0", ""])}),
            ("/admin/users/ben/admin", {"grant": "0"}),
            ("/admin/users/admin/delete", {}), ("/admin/users/nobody/rotate", {}), ("/admin/users/new", {"user_id": "ann"}),
        ])
        # Each server made its own code for this cookie.
        csrf = self.pair.learn("csrf", [c.get_cookie("csrf").value for c in self.pair.clients])
        headers = rnd.choice([{}, {"HX-Request": "true"}])
        if rnd.random() < .97:
            form = {**form, "csrf_token": csrf}
        self.pair.send("POST", path, data=form, headers=headers)


def rows(server):
    """Everything in the database that isn't made up by the server."""
    db = sqlite3.connect(server._database)
    tables = [t for (t,) in db.execute("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name")]
    found = {}
    for table in tables:
        cursor = db.execute(f"SELECT * FROM {table}")
        names = [c[0] for c in cursor.description]
        if table == "audit_events":
            names[names.index("event_id")] = "order"
        secret = [n == "order" or n.endswith("token_hash") or n == "code_hash" for n in names]
        found[table] = sorted(
            repr({n: (v is not None) if s else parsed(v) for n, v, s in zip(names, row, secret)}) for row in cursor)
    db.close()
    return found


SEED = os.environ.get("SAME_ANSWERS_SEED")
ROUNDS = [int(SEED)] if SEED else range(int(os.environ.get("SAME_ANSWERS_ROUNDS", 6)))


@pytest.mark.parametrize("number", ROUNDS)
def test_both_servers_answer_the_same(tmp_path, number):
    seed = int(SEED) if SEED else random.randrange(10 ** 9)
    rnd = random.Random(seed)
    pair = Pair(tmp_path, 1_900_000_000)
    try:
        game = Game(pair, rnd, users=seed % 3 > 0)
        for _ in range(400):
            game.step()
        python, rust = ({t: pair.take_out(i, "\n".join(r)) for t, r in rows(s).items()}
                        for i, s in enumerate(pair.servers))
        for table in python:
            a, b = ("\n".join(sorted(t[table].split("\n"))) for t in (python, rust))
            assert b == a, table
    except Exception as e:
        recent = "\n".join(pair.log[-4:])
        raise AssertionError(f"SAME_ANSWERS_SEED={seed}, after {len(pair.log)} requests:\n{recent}") from e
    finally:
        pair.stop()
