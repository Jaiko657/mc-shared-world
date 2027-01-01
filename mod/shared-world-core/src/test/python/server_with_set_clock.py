"""The real sync server, except that a test decides what time it is.

Leases last minutes, so a test that waited for them to run out would take
hours. ``POST /_test/clock`` sets the time in seconds and ``POST /_test/gc``
runs the cleanup that normally follows a save in the background, so that it
happens at the same point each time a seed is repeated.
"""
import os
import sys
import time as real_time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[5] / "server"))

import sync_server  # noqa: E402


class SetClock:
    now = float(os.environ["TEST_CLOCK"])

    def time(self):
        return self.now

    def __getattr__(self, name):
        return getattr(real_time, name)


clock = SetClock()
sync_server.time = clock


@sync_server.app.post("/_test/clock")
def set_clock():
    clock.now = float(sync_server.request.get_data(as_text=True))
    return "ok"


@sync_server.app.post("/_test/gc")
def run_gc():
    return sync_server._gc_objects_and_manifests(sync_server.get_db())


sync_server.main()
