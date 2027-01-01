"""Lightweight request/span profiler for the sync server.

Always-on, microsecond-cost: a WSGI middleware records per-request
(method, path, status, duration) into a fixed-size in-memory ring buffer.
Optional named spans inside hot paths attach finer-grained timings to the
current request entry. A daemon thread drains finished entries to a JSONL
file off the request thread, so the only thing the request handler ever
pays for is two perf_counter() calls and a deque append.

Designed for a Pi Zero W. Overhead measured at well under 1ms per request
even with a dozen spans, and the flush thread does its disk I/O outside
the request path entirely.

Read API:
    profiler.query(limit=100, before_id=…, route=…, min_ms=…, since=…)
returns the most-recent entries first, drawing from memory and (if
needed) the JSONL file behind it for older history.

Disable entirely with SHARED_WORLD_PROFILER=off.
"""

from __future__ import annotations

import json
import logging
import os
import threading
import time
from collections import deque
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Iterable

# A single monotonically increasing id per process. Cheap enough we don't
# bother atomic_uint — the GIL serialises increments and we only need it
# unique within a process for the dashboard "before_id" cursor.
_next_id = 0
_next_id_lock = threading.Lock()


def _alloc_id() -> int:
    global _next_id
    with _next_id_lock:
        _next_id += 1
        return _next_id


class Profiler:
    """Per-process profiler. One instance per Flask app.

    Thread-local 'current request' lets span() find the entry to attach
    to without the caller having to thread it through.
    """

    def __init__(self, log_path: Path | None = None, max_in_memory: int = 5000,
                 flush_interval: float = 5.0, enabled: bool = True):
        self.enabled = enabled
        self.log_path = Path(log_path) if log_path else None
        self.max_in_memory = max_in_memory
        self.flush_interval = flush_interval
        # finished entries kept in memory, newest at right end
        self._entries: deque[dict[str, Any]] = deque(maxlen=max_in_memory)
        self._entries_lock = threading.Lock()
        # entries queued for flush to disk (drained by background thread)
        self._flush_queue: deque[dict[str, Any]] = deque()
        self._flush_lock = threading.Lock()
        self._local = threading.local()
        self._stopping = threading.Event()
        self._flusher: threading.Thread | None = None
        if self.enabled and self.log_path is not None:
            self.log_path.parent.mkdir(parents=True, exist_ok=True)
            self._flusher = threading.Thread(
                target=self._flush_loop, name="perf-flush", daemon=True)
            self._flusher.start()

    # ----- request lifecycle (called from WSGI middleware) ----------------

    def _request_started(self, environ: dict[str, Any]) -> dict[str, Any] | None:
        if not self.enabled:
            return None
        entry: dict[str, Any] = {
            "id": _alloc_id(),
            "ts": time.time(),
            "_t0": time.perf_counter(),
            "method": environ.get("REQUEST_METHOD", ""),
            "path": environ.get("PATH_INFO", ""),
            "remote_ip": (environ.get("HTTP_X_FORWARDED_FOR", "").split(",")[0].strip()
                          or environ.get("REMOTE_ADDR", "")),
            "status": 0,
            "duration_ms": 0.0,
            "bytes_in": _safe_int(environ.get("CONTENT_LENGTH")),
            "bytes_out": 0,
            "spans": [],
        }
        self._local.current = entry
        return entry

    def _request_finished(self, entry: dict[str, Any], status: int,
                          bytes_out: int, route: str | None) -> None:
        if entry is None:
            return
        t0 = entry.pop("_t0", None)
        entry["duration_ms"] = (time.perf_counter() - t0) * 1000.0 if t0 else 0.0
        entry["status"] = status
        entry["bytes_out"] = bytes_out
        if route is not None:
            entry["route"] = route
        with self._entries_lock:
            self._entries.append(entry)
        if self.log_path is not None:
            with self._flush_lock:
                self._flush_queue.append(entry)
        try:
            del self._local.current
        except AttributeError:
            pass

    def attach_route(self, route: str | None) -> None:
        """Set the matched Flask endpoint on the current request entry."""
        entry = getattr(self._local, "current", None)
        if entry is not None and route is not None:
            entry["route"] = route

    # ----- spans ----------------------------------------------------------

    def note(self, name: str, duration_ms: float) -> None:
        """Record a pre-computed span on the current request.

        Use when wrapping a region in `with profiler.span()` would force
        ugly re-indentation. Pair with `time.perf_counter()` at the
        boundaries: `t0 = perf_counter(); …; profiler.note('x', (perf_counter()-t0)*1000)`.
        """
        if not self.enabled:
            return
        entry = getattr(self._local, "current", None)
        if entry is not None:
            entry["spans"].append({"n": name, "ms": duration_ms})

    @contextmanager
    def span(self, name: str):
        """Time a named block inside the current request.

        Cost: one perf_counter() call on entry, one on exit, one list
        append. Sub-microsecond. Safe to leave on in production.
        Outside of a request (e.g. CLI), this is a no-op.
        """
        if not self.enabled:
            yield
            return
        entry = getattr(self._local, "current", None)
        if entry is None:
            yield
            return
        t0 = time.perf_counter()
        try:
            yield
        finally:
            entry["spans"].append({"n": name, "ms": (time.perf_counter() - t0) * 1000.0})

    # ----- queries (for the API endpoint) ---------------------------------

    def query(self, limit: int = 100, before_id: int | None = None,
              route: str | None = None, min_ms: float = 0.0,
              since: float | None = None,
              include_file: bool = True) -> tuple[list[dict[str, Any]], int | None]:
        """Return up to `limit` matching entries, newest first.

        Cursor: caller passes the smallest id from the previous page as
        `before_id` to fetch the next page.
        """
        out: list[dict[str, Any]] = []
        with self._entries_lock:
            it = reversed(self._entries)
            for e in it:
                if before_id is not None and e["id"] >= before_id:
                    continue
                if not _matches(e, route, min_ms, since):
                    continue
                out.append(e)
                if len(out) >= limit:
                    break
        # If we still want more, fall through to file. The file has
        # entries older than what's in memory (or all of them on a fresh
        # process restart). Stream-read backwards (cheap for JSONL).
        if include_file and self.log_path is not None and len(out) < limit:
            already = {e["id"] for e in out}
            for e in _iter_jsonl_tail(self.log_path, limit_records=limit * 4):
                if e.get("id") in already:
                    continue
                if before_id is not None and e.get("id", 0) >= before_id:
                    continue
                if not _matches(e, route, min_ms, since):
                    continue
                out.append(e)
                if len(out) >= limit:
                    break
        next_before = out[-1]["id"] if len(out) == limit else None
        return out, next_before

    def aggregates(self, window_seconds: float = 3600.0) -> list[dict[str, Any]]:
        """Per-route count + p50/p95/p99/max over the last window."""
        cutoff = time.time() - window_seconds
        buckets: dict[str, list[float]] = {}
        with self._entries_lock:
            for e in self._entries:
                if e["ts"] < cutoff:
                    continue
                key = e.get("route") or e.get("path") or "?"
                buckets.setdefault(key, []).append(e["duration_ms"])
        agg = []
        for route, samples in buckets.items():
            samples.sort()
            n = len(samples)
            agg.append({
                "route": route,
                "count": n,
                "p50": samples[int(n * 0.50)] if n else 0.0,
                "p95": samples[min(int(n * 0.95), n - 1)] if n else 0.0,
                "p99": samples[min(int(n * 0.99), n - 1)] if n else 0.0,
                "max": samples[-1] if n else 0.0,
            })
        agg.sort(key=lambda r: r["p95"], reverse=True)
        return agg

    def slowest(self, limit: int = 10, since_seconds: float | None = None) -> list[dict[str, Any]]:
        cutoff = time.time() - since_seconds if since_seconds else None
        with self._entries_lock:
            xs = [e for e in self._entries if cutoff is None or e["ts"] >= cutoff]
        xs.sort(key=lambda e: e["duration_ms"], reverse=True)
        return xs[:limit]

    # ----- background flush -----------------------------------------------

    def _flush_loop(self) -> None:
        while not self._stopping.wait(self.flush_interval):
            try:
                self._drain_to_disk()
            except Exception:
                logging.exception("perf flush failed")
        # final flush on shutdown
        try:
            self._drain_to_disk()
        except Exception:
            pass

    def _drain_to_disk(self) -> None:
        if self.log_path is None:
            return
        with self._flush_lock:
            if not self._flush_queue:
                return
            batch = list(self._flush_queue)
            self._flush_queue.clear()
        # Rotate if file too big — keeps SD-card use bounded. 10 MiB cap,
        # one .1 backup. JSONL means losing the tail is fine.
        try:
            if self.log_path.exists() and self.log_path.stat().st_size > 10 * 1024 * 1024:
                bak = self.log_path.with_suffix(self.log_path.suffix + ".1")
                try:
                    if bak.exists():
                        bak.unlink()
                except OSError:
                    pass
                try:
                    self.log_path.rename(bak)
                except OSError:
                    pass
        except OSError:
            pass
        with open(self.log_path, "a", encoding="utf-8") as f:
            for e in batch:
                # strip internal fields and use compact JSON
                e2 = {k: v for k, v in e.items() if not k.startswith("_")}
                f.write(json.dumps(e2, separators=(",", ":")) + "\n")

    def stop(self) -> None:
        self._stopping.set()
        if self._flusher is not None:
            self._flusher.join(timeout=2.0)


# ---------------------------------------------------------------------------
# WSGI middleware
# ---------------------------------------------------------------------------


class WsgiMiddleware:
    """Wraps a WSGI app to feed every request through the profiler.

    Has to count response bytes by intercepting start_response and the
    iterable; this is the standard pattern and adds a few-hundred-ns of
    overhead per chunk. For a single-threaded Pi server it's invisible.
    """

    def __init__(self, app, profiler: Profiler):
        self.app = app
        self.profiler = profiler

    def __call__(self, environ, start_response):
        if not self.profiler.enabled:
            return self.app(environ, start_response)
        entry = self.profiler._request_started(environ)
        status_box: list[int] = [0]
        bytes_box = [0]

        def _start_response(status, headers, exc_info=None):
            try:
                status_box[0] = int(status.split(" ", 1)[0])
            except (ValueError, IndexError):
                status_box[0] = 0
            return start_response(status, headers, exc_info)

        try:
            body_iter = self.app(environ, _start_response)
        except Exception:
            self.profiler._request_finished(entry, 500, 0, None)
            raise

        # Wrap the response iterable so we can sum bytes and finalise the
        # entry when streaming completes. file_wrapper paths (send_file)
        # never iterate into Python so we still finalise in `close()` or
        # via the generator exhaustion.
        def _wrapped():
            try:
                for chunk in body_iter:
                    if chunk:
                        bytes_box[0] += len(chunk)
                    yield chunk
            finally:
                # finalise: try to grab route name now that the request
                # has been dispatched. Best effort — outside a Flask
                # request context this just stays as 'path'.
                route = None
                try:
                    from flask import request as _req  # local to avoid hard dep at import
                    route = _req.endpoint
                except Exception:
                    pass
                self.profiler._request_finished(entry, status_box[0], bytes_box[0], route)
                close = getattr(body_iter, "close", None)
                if close is not None:
                    try:
                        close()
                    except Exception:
                        pass

        return _wrapped()


# ---------------------------------------------------------------------------
# helpers
# ---------------------------------------------------------------------------


def _safe_int(s) -> int:
    try:
        return int(s) if s else 0
    except (TypeError, ValueError):
        return 0


def _matches(e: dict[str, Any], route: str | None,
             min_ms: float, since: float | None) -> bool:
    if route and route not in (e.get("route", ""), e.get("path", "")):
        return False
    if min_ms and e.get("duration_ms", 0.0) < min_ms:
        return False
    if since and e.get("ts", 0.0) < since:
        return False
    return True


def _iter_jsonl_tail(path: Path, limit_records: int) -> Iterable[dict[str, Any]]:
    """Yield JSON records from `path` newest-first.

    Reads at most ~1 MiB from the end of the file. Sufficient for the
    dashboard; if the user wants real history they should query the file
    directly. Robust to partial last lines (in-flight flush).
    """
    try:
        size = path.stat().st_size
    except OSError:
        return
    read_bytes = min(size, 1024 * 1024)
    try:
        with open(path, "rb") as f:
            f.seek(size - read_bytes)
            blob = f.read()
    except OSError:
        return
    lines = blob.split(b"\n")
    # If we didn't start at offset 0, the first line is likely a partial.
    if read_bytes < size and lines:
        lines = lines[1:]
    yielded = 0
    for raw in reversed(lines):
        if not raw:
            continue
        try:
            yield json.loads(raw)
        except json.JSONDecodeError:
            continue
        yielded += 1
        if yielded >= limit_records:
            return


# ---------------------------------------------------------------------------
# factory
# ---------------------------------------------------------------------------


def make_profiler(log_dir: Path) -> Profiler:
    """Default factory: respects SHARED_WORLD_PROFILER (=off disables) and
    writes to <log_dir>/perf.jsonl."""
    enabled = os.environ.get("SHARED_WORLD_PROFILER", "on").lower() not in {"0", "off", "false", "no"}
    log_path = Path(log_dir) / "perf.jsonl" if enabled else None
    return Profiler(log_path=log_path, enabled=enabled)
