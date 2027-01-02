#!/usr/bin/env python3
"""How much memory and processor time a sync server needs.

    python3 measure.py target/release/shared-world-server
    python3 measure.py ../server/.venv/bin/python ../server/sync_server.py

Starts the server on an empty temporary folder, and plays the part of one
player: shares a world of 85 MB, saves twice more after changing a little, and
downloads it all. Linux only. Only needs Python, so it also runs on a Pi; the
numbers don't include this script itself.
"""
import hashlib
import http.client
import json
import os
import random
import socket
import subprocess
import sys
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

CHUNKS = int(os.environ.get("CHUNKS", 16384))  # 16 region files
IDLE = int(os.environ.get("IDLE", 10))


def main():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    with tempfile.TemporaryDirectory(dir=os.environ.get("WORK")) as folder:
        env = {"SHARED_WORLD_PROFILE": "small", **os.environ, "SHARED_WORLD_DATA": folder}
        started = time.time()
        server = subprocess.Popen([*sys.argv[1:], "serve", "--port", str(port)], env=env, stderr=subprocess.DEVNULL)
        try:
            while True:
                try:
                    call(port, "GET", "/api/health")
                    break
                except OSError:
                    time.sleep(0.02)
                    assert server.poll() is None, "the server didn't start"
            print(f"started in {time.time() - started:.2f} s")
            measure(server.pid, port)
        finally:
            server.terminate()
            server.wait()


def call(port, method, path, body=None, headers=None):
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=600)
    connection.request(method, path, json.dumps(body) if isinstance(body, dict) else body, headers or {})
    answer = connection.getresponse()
    data = answer.read()
    connection.close()
    assert answer.status == 200, (path, answer.status, data[:300])
    return json.loads(data) if answer.getheader("Content-Type", "").startswith("application/json") else data


def measure(pid, port):
    proc = Path(f"/proc/{pid}")
    hertz = os.sysconf("SC_CLK_TCK")

    def cpu():
        fields = (proc / "stat").read_text().rpartition(")")[2].split()
        return (int(fields[11]) + int(fields[12])) / hertz

    def memory(name):
        line = next(x for x in (proc / "status").read_text().splitlines() if x.startswith(name))
        return int(line.split()[1]) / 1024

    def switches():
        return sum(int(x.split()[1]) for task in (proc / "task").iterdir()
                   for x in (task / "status").read_text().splitlines() if "ctxt_switches" in x)

    def step(name, work):
        before, start = cpu(), time.time()
        result = work()
        print(f"{name:34} {cpu() - before:7.2f} s of processor time in {time.time() - start:6.2f} s,"
              f" {memory('VmRSS'):6.1f} MB now, {memory('VmHWM'):6.1f} MB at most")
        return result

    def idle():
        before, start = cpu(), switches()
        time.sleep(IDLE)
        print(f"{'  then idle':34} {(cpu() - before) / IDLE:7.2%} of one core, woken"
              f" {(switches() - start) / IDLE:.1f} times a second, {memory('VmRSS'):.1f} MB")

    rnd = random.Random(1)
    chunks = [rnd.randbytes(rnd.randrange(1000, 9500)) for _ in range(CHUNKS)]
    world = call(port, "POST", "/api/worlds", {"display_name": "Measured"})["world_id"]
    print(f"{'just started':34} {cpu():7.2f} s of processor time, {memory('VmRSS'):.1f} MB")
    idle()

    def upload(bodies):
        batches = [bodies[i:i + 200] for i in range(0, len(bodies), 200)]
        with ThreadPoolExecutor(2) as pool:
            list(pool.map(lambda batch: call(port, "POST", "/api/objects/_batch", b"".join(
                hashlib.sha256(b).digest() + len(b).to_bytes(8, "big") + b for b in batch)), batches))

    def save(version, new):
        lease = call(port, "POST", f"/api/worlds/{world}/lease/acquire", {
            "account": "a", "display_name": "A", "base_version": version})["lease_token"]
        hashes = [hashlib.sha256(c).hexdigest() for c in chunks]
        call(port, "POST", "/api/objects/missing", {"hashes": hashes})
        upload(new)
        entries = []
        for region in range(0, CHUNKS, 1024):
            part = range(region, min(region + 1024, CHUNKS))
            entries.append({"path": f"region/r.{region // 1024:03}.0.mca", "kind": "region", "size": 0, "chunks": [
                {"x": i % 32, "z": i % 1024 // 32, "h": hashes[i], "s": len(chunks[i]), "t": 1700000000} for i in part]})
        raw = json.dumps({"format": 1, "entries": entries}, separators=(",", ":")).encode()
        manifest = call(port, "POST", "/api/manifests", raw)["hash"]
        call(port, "POST", f"/api/worlds/{world}/commit", {
            "lease_token": lease, "base_version": version, "manifest_hash": manifest})
        return manifest

    manifest = step(f"first save, {sum(map(len, chunks)) / 1e6:.0f} MB", lambda: save(0, chunks))
    for version in (1, 2):
        some = rnd.sample(range(CHUNKS), min(300, CHUNKS))
        for i in some:
            chunks[i] = rnd.randbytes(len(chunks[i]))
        manifest = step("save with 300 changed chunks", lambda: save(version, [chunks[i] for i in some]))

    def download():
        raw = json.loads(json.dumps(call(port, "GET", f"/api/manifests/{manifest}")))
        hashes = [c["h"] for e in raw["entries"] for c in e["chunks"]]
        with ThreadPoolExecutor(2) as pool:
            sizes = pool.map(lambda i: len(call(port, "POST", "/api/objects/_fetch", {"hashes": hashes[i:i + 200]})),
                             range(0, len(hashes), 200))
            assert sum(sizes) == sum(map(len, chunks)) + 40 * CHUNKS
    step("download it all", download)
    step("500 status checks", lambda: [call(port, "GET", f"/api/worlds/{world}/status") for _ in range(500)])
    time.sleep(6)
    idle()


if __name__ == "__main__":
    main()
