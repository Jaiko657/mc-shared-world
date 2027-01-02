"""Runs these tests against the Rust server instead, over real HTTP.

Set SHARED_WORLD_SERVER_BIN to a build of it that has the tests' hooks:

    cd server-rs && cargo build --features test-hooks
    cd ../server && SHARED_WORLD_SERVER_BIN=../server-rs/target/debug/shared-world-server \\
        python -m pytest tests -q

`RustServer` stands in for the `sync_server` module. It offers what most tests
use of it. A test that reaches for anything else is about how the Python server
works inside, and is skipped.
"""
from __future__ import annotations

import contextlib
import http.client
import json
import os
import re
import socket
import sqlite3
import subprocess
import sys
import time
import types
from http.cookies import SimpleCookie
from pathlib import Path
from urllib.parse import quote, urlencode, urljoin, urlsplit

import pytest
from werkzeug.datastructures import Headers

SERVER_DIR = Path(__file__).resolve().parents[1]
BINARY = os.environ.get("SHARED_WORLD_SERVER_BIN")
if BINARY:
    BINARY = str(Path(BINARY).resolve(strict=True))

PYTHON = [sys.executable, str(SERVER_DIR / "sync_server.py")]
# How to run a command of the server under test.
COMMAND = [BINARY] if BINARY else PYTHON


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def wait_for(port: int, process: subprocess.Popen) -> None:
    for _ in range(1000):
        with contextlib.suppress(OSError), socket.create_connection(("127.0.0.1", port), 1):
            return
        assert process.poll() is None, "the server stopped"
        time.sleep(0.01)
    raise AssertionError("the server didn't start")


class Response:
    def __init__(self, status: int, headers: list, data: bytes):
        self.status_code, self.data = status, data
        self.headers = Headers(headers)

    def get_data(self, as_text=False):
        return self.data.decode() if as_text else self.data

    def get_json(self):
        assert self.headers["Content-Type"].startswith("application/json"), self.data[:200]
        return json.loads(self.data)


class Client:
    """Like Flask's test client."""

    def __init__(self, server: RustServer):
        self._server = server
        self._cookies: dict[str, str] = {}

    def __enter__(self):
        return self

    def __exit__(self, *_):
        pass

    def set_cookie(self, name, value, domain=None):
        self._cookies[name] = value

    def get_cookie(self, name):
        value = self._cookies.get(name)
        return None if value is None else types.SimpleNamespace(value=value)

    def delete_cookie(self, name):
        self._cookies.pop(name, None)

    @contextlib.contextmanager
    def session_transaction(self):
        """Signs in with cookies from the Python server, as after replacing it."""
        session = {}
        yield session
        self.set_cookie("admin_auth", self._server.python()._sign_admin_auth(session["admin_user"]))
        self.set_cookie("csrf", session["csrf"])

    def open(self, path, method, *, json=None, data=None, headers=None, content_type=None,
             follow_redirects=False):
        headers = dict(headers or {})
        if json is not None:
            data, content_type = globals()["json"].dumps(json).encode(), "application/json"
        elif isinstance(data, dict):
            data, content_type = urlencode(data).encode(), "application/x-www-form-urlencoded"
        elif isinstance(data, str):
            data = data.encode()
        if content_type:
            headers["Content-Type"] = content_type
        if self._cookies:
            headers["Cookie"] = "; ".join(f"{k}={v}" for k, v in self._cookies.items())
        response = self._server.request(method, path, data, headers)
        for line in response.headers.get_all("Set-Cookie"):
            for name, cookie in SimpleCookie(line).items():
                if cookie["max-age"] == "0":
                    self.delete_cookie(name)
                else:
                    self._cookies[name] = cookie.value
        if follow_redirects and response.status_code in (302, 303):
            to = urlsplit(urljoin(path, response.headers["Location"]))
            return self.open(to.path + ("?" + to.query if to.query else ""), "GET",
                             follow_redirects=True)
        return response

    def get(self, path, **kw):
        return self.open(path, "GET", **kw)

    def post(self, path, **kw):
        return self.open(path, "POST", **kw)

    def put(self, path, **kw):
        return self.open(path, "PUT", **kw)

    def delete(self, path, **kw):
        return self.open(path, "DELETE", **kw)


class RustServer:
    __file__ = str(SERVER_DIR / "sync_server.py")
    # Settings that tests change, and their names in the environment.
    SETTINGS = {"MAX_OBJECT_BYTES": "SHARED_WORLD_MAX_OBJECT_BYTES"}

    def __init__(self, data: Path, program=COMMAND):
        self._program = program
        self.DATA_DIR = data
        self.OBJECTS_DIR = data / "objects"
        self.MANIFESTS_DIR = data / "manifests"
        self.app = types.SimpleNamespace(
            test_client=lambda: Client(self), app_context=contextlib.nullcontext, config={},
            url_map=types.SimpleNamespace(iter_rules=self.routes))
        self.now_seconds = self._real_time
        self._set_clock = None
        self._database = data / "shared_world.sqlite"
        self._settings = {}
        self._run_with = []
        self._as_user = {}
        self._process = self._python = None
        self._connections = []

    # ----- the process -----

    def start(self):
        self._port = free_port()
        self._process = subprocess.Popen(
            [*self._run_with, *self._program, "serve", "--port", str(self._port)], env={**os.environ, **self._settings})
        wait_for(self._port, self._process)

    def stop(self):
        while self._connections:
            self._connections.pop().close()
        if self._process:
            self._process.terminate()
            self._process.wait(10)
            self._process = None

    def request(self, method, path, data=None, headers=()) -> Response:
        if not self._process:
            self.start()
        # A test may have set the clock.
        if self.now_seconds != self._real_time:
            now = self.now_seconds()
            if now != self._set_clock:
                self._set_clock = now
                assert self._send("POST", "/_test/clock", str(now).encode(), self._as_user).status_code == 200
        return self._send(method, path, data, headers)

    def _send(self, method, path, data=None, headers=()) -> Response:
        connection = http.client.HTTPConnection("127.0.0.1", self._port, timeout=60)
        try:
            connection.request(method, quote(path, safe="/?=&%"), body=data, headers=dict(headers))
            r = connection.getresponse()
            return Response(r.status, r.getheaders(), r.read())
        finally:
            connection.close()

    def _hook(self, path):
        response = self.request("POST", "/_test/" + path)
        assert response.status_code == 200, response.data
        return response.get_json()

    def _command(self, *args) -> int:
        return subprocess.run([*self._program, *args]).returncode

    # ----- what tests use of sync_server -----

    @staticmethod
    def _real_time():
        return int(time.time())

    def get_db(self):
        db = sqlite3.connect(self.DB_PATH, isolation_level=None)
        db.row_factory = sqlite3.Row
        self._connections.append(db)
        return db

    @property
    def DB_PATH(self):
        if not self._process:
            self.start()  # creates the database
        return self._database

    def _hold_database_open(self):
        # The Rust server does so itself.
        return types.SimpleNamespace(close=lambda: None)

    @staticmethod
    def routes():
        """The addresses it answers, written like Flask does."""
        lines = subprocess.run([BINARY, "routes"], capture_output=True, text=True, check=True).stdout
        for line in lines.splitlines():
            method, rule, endpoint = line.split(" ")
            rule = re.sub(r"(objects|manifests)/{}", r"\1/<hash_hex>", rule)
            rule = rule.replace("worlds/{}", "worlds/<world_id>").replace("{}", "<other>")
            yield types.SimpleNamespace(methods={method}, rule=rule, endpoint=endpoint)

    def _object_path(self, h):
        return self.OBJECTS_DIR / h[:2] / h

    def _gc_objects_and_manifests(self, _db, safety_window_seconds=None):
        window = "" if safety_window_seconds is None else f"?window={safety_window_seconds}"
        return self._hook("gc" + window)

    def _delete_abandoned_shares(self, _db):
        # With a window in which nothing else is deleted.
        self._hook(f"gc?window={10 ** 10}&shares=1")

    def startup_recovery(self):
        self._hook("recover")

    def _invalidate_object_hashes_cache(self):
        self._hook("forget")

    @property
    def _MANIFEST_HASHES_CACHE(self):
        return types.SimpleNamespace(clear=self._invalidate_object_hashes_cache)

    def _lock_data_dir(self):
        self.start()
        return types.SimpleNamespace(close=self.stop)

    def _cli_backup(self, args):
        return self._command("backup", args.dest, *["--force"] * args.force)

    def _cli_restore(self, args):
        self.stop()
        return self._command("restore", args.source, *["--force"] * args.force)

    def __getattr__(self, name):
        if name in ("NEWEST_API", "OLDEST_API", "API_VERSIONS", "TUNING", "hash_secret", "MAX_OBJECT_BYTES"):
            return getattr(self.python(), name)
        if name.startswith("__"):
            raise AttributeError(name)
        pytest.skip(f"only the Python server has {name}")

    def __setattr__(self, name, value):
        if name in self.SETTINGS:
            self._settings[self.SETTINGS[name]] = str(value)
            self.stop()  # starts again with the next request
        elif name in ("NEWEST_API", "OLDEST_API", "API_VERSIONS", "TUNING"):
            pytest.skip(f"{name} can't be changed in the Rust server")
        else:
            super().__setattr__(name, value)

    def python(self):
        """The Python server's module on the same data, for its constants."""
        if not self._python:
            sys.modules.pop("sync_server", None)
            sys.path.insert(0, str(SERVER_DIR))
            import sync_server
            self._python = sync_server
            sys.modules["sync_server"] = self
        return self._python
