"""Runs real requests on real threads, but lets only one thread move at a time,
so a test can try every order in which they could overlap.

A thread can be switched out before each database statement, file operation and
lock. ``Explorer.explore`` runs the same scenario again and again, and covers
every order with at most ``switches`` forced switches. Most concurrency bugs
need only one or two. Add a scenario by writing a function that prepares a
world and returns the things to run at once, plus a check for afterwards.
"""
from __future__ import annotations

import hashlib
import json
import os
import shutil
import sqlite3
import threading
import time
from pathlib import Path

LOCKS = ("_STORE_LOCK", "_GC_RUNNING_LOCK", "_BATCH_LOCK",
         "_OBJECT_HASHES_LOCK", "_MANIFEST_HASHES_LOCK")
# Statements that can't affect another request. Not switching there keeps the
# number of orders down.
QUIET_TABLES = (" FROM users ", "INTO audit_events ")


class Schedule:
    """One run. ``plan`` maps the number of a choice to the thread to pick
    there; every other choice keeps the current thread running."""

    def __init__(self, plan: dict[int, int]):
        self.plan = plan
        self.choices: list[tuple[int, tuple[int, ...], bool]] = []
        self.trace: list[tuple[int, str]] = []
        self.errors: list[str] = []
        self._turn: dict[int, threading.Semaphore] = {}
        self._live: list[int] = []
        self._blocked: set[int] = set()
        self._current: int | None = None

    def _pick(self, can_stay: bool) -> int | None:
        options = [t for t in self._live if t not in self._blocked]
        if not options:
            self._blocked.clear()  # let the waiting ones try again
            options = list(self._live)
        if not options:
            return None
        default = self._current if can_stay and self._current in options else options[0]
        choice = self.plan.get(len(self.choices), default)
        self.choices.append((default, tuple(options), can_stay))
        assert choice in options, "the scenario does not repeat exactly"
        return choice

    def point(self, label: str, blocked: bool = False) -> None:
        """The current thread is about to do ``label``, or can't yet."""
        me = getattr(threading.current_thread(), "schedule_id", None)
        if me is None:
            return
        self.trace.append((me, label))
        if blocked:
            self._blocked.add(me)
        chosen = self._pick(not blocked)
        if chosen != me:
            self._current = chosen
            self._turn[chosen].release()
            self._turn[me].acquire()
        self._blocked.discard(me)

    def unblock(self) -> None:
        self._blocked.clear()

    def run(self, actions) -> None:
        def body(i, action):
            self._turn[i].acquire()
            try:
                action()
            except Exception as e:
                self.errors.append(f"thread {i} raised {e!r}")
            self._live.remove(i)
            self._blocked.clear()
            following = self._pick(False)
            if following is not None:
                self._current = following
                self._turn[following].release()

        threads = []
        for i, action in enumerate(actions):
            self._turn[i] = threading.Semaphore(0)
            self._live.append(i)
            t = threading.Thread(target=body, args=(i, action), daemon=True)
            t.schedule_id = i
            t.start()
            threads.append(t)
        self._current = self._pick(False)
        self._turn[self._current].release()
        for t in threads:
            t.join(30)
            assert not t.is_alive(), f"stuck after {self.trace[-10:]}"

    def describe(self) -> str:
        lines, last = [], None
        for thread, label in self.trace:
            if thread != last:
                lines.append(f"  thread {thread}:")
            lines.append(f"    {label}")
            last = thread
        return "\n".join(lines)


class Clock:
    """Stands in for the server's ``time`` module."""

    def __init__(self, point):
        self.now = 1_000_000
        self._point = point

    def __getattr__(self, name):
        return getattr(time, name)

    def time(self):
        return self.now

    def sleep(self, _seconds):
        self._point("sleep")


class Explorer:
    """Hooks the server module up to the schedule. ``monkeypatch`` undoes it."""

    def __init__(self, server, tmp_path: Path, monkeypatch):
        self.server = server
        self.before_step = None  # set to watch or stop every step, without threads
        self._tmp = tmp_path
        self._runs = 0
        self._schedule: Schedule | None = None
        self.clock = Clock(self._point)
        monkeypatch.setattr(server, "time", self.clock)
        self._patch_files(monkeypatch)
        self._patch_database(monkeypatch)

    def _point(self, label, blocked=False):
        if self.before_step is not None:
            self.before_step(label)
        if self._schedule is not None:
            self._schedule.point(label, blocked)

    def _patch_files(self, monkeypatch):
        def hooked(owner, name):
            original = getattr(owner, name)

            def call(target, *args, **kwargs):
                self._point(f"{name} {Path(target).name[:12]}")
                return original(target, *args, **kwargs)
            monkeypatch.setattr(owner, name, call)
        hooked(os, "replace")
        if hasattr(os, "sync"):
            monkeypatch.setattr(os, "sync", lambda: self._point("flush to disk"))
        for name in ("unlink", "exists", "read_bytes"):
            hooked(Path, name)

    def _patch_database(self, monkeypatch):
        explorer, connect = self, sqlite3.connect

        class Connection(sqlite3.Connection):
            def _when_free(self, call, sql, args):
                if not any(table in sql for table in QUIET_TABLES):
                    explorer._point("sql " + " ".join(sql.split())[:60])
                while True:
                    try:
                        result = call(sql, *args)
                    except sqlite3.OperationalError as e:
                        if "locked" not in str(e) or explorer._schedule is None:
                            raise
                        explorer._point("wait for the database", blocked=True)
                        continue
                    if explorer._schedule is not None:
                        explorer._schedule.unblock()
                    return result

            def execute(self, sql, *args):
                if sql.startswith("PRAGMA synchronous"):
                    sql = "PRAGMA synchronous=OFF"  # thousands of runs; no real disk waits
                return self._when_free(super().execute, sql, args)

            def executemany(self, sql, *args):
                return self._when_free(super().executemany, sql, args)

        def patched(path, **kwargs):
            kwargs.update(factory=Connection, timeout=0)
            connection = connect(path, **kwargs)
            sqlite3.Connection.execute(connection, "PRAGMA synchronous=OFF")
            return connection
        monkeypatch.setattr(sqlite3, "connect", patched)

    def _make_lock(self, name):
        explorer = self

        class Lock:
            held = False

            def acquire(self, blocking=True):
                explorer._point("lock " + name)
                while self.held:
                    if not blocking:
                        return False
                    explorer._point("wait for " + name, blocked=True)
                self.held = True
                return True

            def release(self):
                self.held = False
                if explorer._schedule is not None:
                    explorer._schedule.unblock()

            def __enter__(self):
                self.acquire()

            def __exit__(self, *_exc):
                self.release()
        return Lock()

    def forget(self):
        """Drop what the server holds in memory, like a restart does."""
        s = self.server
        for name in LOCKS:
            setattr(s, name, self._make_lock(name))
        s._OBJECT_HASHES_CACHE = None
        s._MANIFEST_HASHES_CACHE.clear()
        s._STORAGE_STATS_CACHE = None

    def fresh_server(self) -> Path:
        """Start over with an empty data folder."""
        s = self.server
        self._runs += 1
        data = self._tmp / f"run{self._runs}"
        s.DATA_DIR, s.DB_PATH = data, data / "shared_world.sqlite"
        s.OBJECTS_DIR, s.MANIFESTS_DIR = data / "objects", data / "manifests"
        s.LOGS_DIR = data / "logs"
        self.clock.now = 1_000_000
        self.forget()
        s.ensure_storage()
        s.init_db()
        return data

    def explore(self, scenario, switches: int = 2) -> int:
        """Run ``scenario`` in every order. Returns how many there were."""
        pending: list[dict[int, int]] = [{}]
        runs = 0
        while pending:
            plan = pending.pop()
            data = self.fresh_server()
            actions, check = scenario()
            schedule = self._schedule = Schedule(plan)
            try:
                schedule.run(actions)
            finally:
                self._schedule = None
            runs += 1
            problems = schedule.errors + check()
            assert not problems, f"{problems} in this order:\n{schedule.describe()}"
            shutil.rmtree(data)

            used = sum(1 for k, t in plan.items()
                       if schedule.choices[k][2] and t != schedule.choices[k][0])
            for k in range(max(plan, default=-1) + 1, len(schedule.choices)):
                default, options, forced = schedule.choices[k]
                if forced and used >= switches:
                    continue
                pending += [{**plan, k: t} for t in options if t != default]
        return runs


def sha256(body: bytes) -> str:
    return hashlib.sha256(body).hexdigest()


class Player:
    """Sends the same requests as the mod's WorldSync."""

    def __init__(self, server, account: str):
        self.account = account
        self.http = server.app.test_client()
        self.token = None

    def create_world(self) -> str:
        return self.http.post("/api/worlds", json={"display_name": "W"}).get_json()["world_id"]

    def acquire(self, world: str) -> int:
        r = self.http.post(f"/api/worlds/{world}/lease/acquire", json={
            "account": self.account, "display_name": self.account,
            "heartbeat_interval_seconds": 600, "lease_seconds": 6000})
        if r.status_code == 200:
            self.token = r.get_json()["lease_token"]
        return r.status_code

    def upload(self, files: dict[str, bytes]) -> str:
        """Returns the manifest hash. Like the mod, tries again once if
        cleanup removed something in the meantime."""
        raw = json.dumps({"format": 1, "entries": [
            {"path": p, "hash": sha256(b), "size": len(b)} for p, b in sorted(files.items())
        ]}, separators=(",", ":")).encode()
        bodies = {sha256(b): b for b in files.values()}
        for _ in range(2):
            missing = self.http.post("/api/objects/missing",
                                     json={"hashes": list(bodies)}).get_json()["missing"]
            if missing:
                self.http.post("/api/objects/_batch", data=b"".join(
                    bytes.fromhex(h) + len(bodies[h]).to_bytes(8, "big") + bodies[h]
                    for h in missing))
            if self.http.post("/api/manifests", data=raw).status_code != 409:
                break
        return sha256(raw)

    def publish(self, what, world, manifest_hash, base=0) -> int:
        return self.http.post(f"/api/worlds/{world}/{what}", json={
            "lease_token": self.token, "base_version": base,
            "manifest_hash": manifest_hash}).status_code

    def save(self, world, files, base=0) -> int:
        return self.publish("commit", world, self.upload(files), base)


def damage(server, data: Path | None = None) -> list[str]:
    """Everything that stops a published version or autosave from downloading."""
    data = data or server.DATA_DIR
    db = sqlite3.connect(data / "shared_world.sqlite")
    saves = db.execute(
        "SELECT 'v' || version, manifest_hash FROM world_versions UNION ALL "
        "SELECT 'autosave', checkpoint_manifest_hash FROM worlds "
        " WHERE checkpoint_manifest_hash IS NOT NULL").fetchall()
    db.close()
    problems = []
    for name, h in saves:
        manifest = data / "manifests" / h[:2] / f"{h}.json"
        raw = manifest.read_bytes() if manifest.is_file() else b""
        if sha256(raw) != h:
            problems.append(f"{name}: manifest missing or damaged")
            continue
        for e in json.loads(raw)["entries"]:
            body = data / "objects" / e["hash"][:2] / e["hash"]
            if not body.is_file() or sha256(body.read_bytes()) != e["hash"]:
                problems.append(f"{name}: {e['path']} missing or damaged")
    return problems
