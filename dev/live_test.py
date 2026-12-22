#!/usr/bin/env python3
"""Tests that live changes keep the day and night maps in step: a chunk that changes is drawn again
in both, both are announced on /api/events, and both serve the new picture.

    dev/live_test.py BINARY

Everything is deleted at the end.
"""

import gzip
import hashlib
import json
import os
import shutil
import socket
import struct
import sys
import tempfile
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import http_test as base  # noqa: E402
from http_test import check  # noqa: E402


def s(text):
    b = text.encode()
    return struct.pack(">H", len(b)) + b


def body(block, light, seen):
    """One chunk at 0, 0 of one block, as the mod sends it."""
    columns = struct.pack(">HhhBBBB", 0, 64, 64, 0, light, 0, 0) * 256
    layer = struct.pack(">Bb", 0, 0) + b"\xff" * 32 + struct.pack(">H", 1) + s(block) + bytes([1]) + s("minecraft:plains") + columns
    return b"SMC1" + s("minecraft:overworld") + struct.pack(">H", 1) + struct.pack(">iiqB", 0, 0, seen, 1) + layer


def run(binary):
    data = tempfile.mkdtemp(prefix="jm-map-live-test-")
    server = None
    try:
        key = base.setup(binary, data)
        port = base.free_port()
        server = base.start(binary, data, port, {"DRAW_QUIET": "0"})

        def upload(raw):
            packed = gzip.compress(raw)
            extra = b"Content-Encoding: gzip\r\nContent-Type: application/octet-stream\r\n"
            # Uploads come at most so often, as for the mod.
            for _ in range(30):
                a = base.ask(port, base.contribute(b"POST", b"v1/chunks", key, len(packed), extra, packed))
                if base.status(a) != 429:
                    return base.status(a)
                time.sleep(float(base.header(a, b"retry-after") or b"1"))
            return 429

        def tile(view):
            a = base.ask(port, base.get(f"/tiles/test/overworld/{view}/0%2C0.png".encode()))
            return hashlib.sha256(base.body(a)).hexdigest() if base.status(a) == 200 else None

        def wait_for(what, most=30):
            until = time.time() + most
            while time.time() < until:
                if what():
                    return True
                time.sleep(0.2)
            return False

        seen = int(time.time() * 1000) - 60_000
        check("a chunk is taken", upload(body("minecraft:stone", 0, seen)) == 200)
        check("it is drawn by day and night", wait_for(lambda: tile("day") and tile("night")))
        events = []

        def listen():
            sock = socket.create_connection(("127.0.0.1", port))
            sock.sendall(b"GET /api/events HTTP/1.1\r\nHost: test\r\n\r\n")
            buf = b""
            while True:
                got = sock.recv(65536)
                if not got:
                    return
                buf += got
                while b"\n\n" in buf:
                    one, buf = buf.split(b"\n\n", 1)
                    if one.startswith(b"event: tile"):
                        events.append(json.loads(one.split(b"data: ", 1)[1]))

        threading.Thread(target=listen, daemon=True).start()
        time.sleep(1.5)
        for n, (block, light) in enumerate([("minecraft:sand", 0), ("minecraft:sand", 15), ("minecraft:dirt", 7)]):
            day, night = tile("day"), tile("night")
            events.clear()
            check(f"change {n + 1} is taken", upload(body(block, light, seen + 1000 * (n + 1))) == 200)
            changed = wait_for(lambda: tile("night") != night and (light == 15 and n == 1 or tile("day") != day))
            check(f"change {n + 1}: drawn again at night" + ("" if light == 15 and n == 1 else " and by day"), changed, (day, tile("day"), night, tile("night")))
            views = lambda: {e["view"]["kind"] for e in events if e["x"] == 0 and e["z"] == 0}
            wanted = {"night"} if (light == 15 and n == 1) else {"day", "night"}
            told = wait_for(lambda: wanted <= views(), 45)
            check(f"change {n + 1}: {' and '.join(sorted(wanted))} announced", told, events)
    finally:
        if server is not None:
            server.kill()
        shutil.rmtree(data, ignore_errors=True)


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    run(os.path.abspath(sys.argv[1]))
    print(f"{len(base.FAILED)} failed" if base.FAILED else "all passed")
    sys.exit(1 if base.FAILED else 0)


if __name__ == "__main__":
    main()
