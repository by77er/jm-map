#!/usr/bin/env python3
"""Tests what the CDN relies on: tiles addressed by a hash of their picture, block manifests that say
which tiles there are with their versions, and the host name that serves only those.

    dev/cdn_test.py BINARY

- A block manifest lists a layer's tiles in 32 × 32 of them, each with the first 12 hex digits of
  the SHA-256 of its picture, and is checked each time (no-cache) with an ETag, so a cache gets a
  304 while it stays the same.
- A tile asked for with its current version may be kept for good; any other ask is checked.
- A chunk sent again the same keeps its tiles' versions, so caches keep them; a changed one gets new
  versions by day and night together, in the manifests and in the live updates, thumbnails too.
- On TILES_HOST only tiles, thumbnails and manifests are served, for the page at TILES_ORIGIN.

Everything is deleted at the end.
"""

import hashlib
import json
import os
import shutil
import socket
import sys
import tempfile
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import http_test as base  # noqa: E402
from http_test import check  # noqa: E402
import live_test  # noqa: E402

PAGE = "https://map.example"
LAYER = "test/overworld/{}"


def run(binary):
    data = tempfile.mkdtemp(prefix="jm-map-cdn-test-")
    server = None
    try:
        key = base.setup(binary, data)
        port = base.free_port()
        env = {"DRAW_QUIET": "0", "TILES_HOST": "tiles.test", "TILES_URL": "https://tiles.test", "TILES_ORIGIN": PAGE}
        server = base.start(binary, data, port, env)

        def upload(raw):
            import gzip
            packed = gzip.compress(raw)
            extra = b"Content-Encoding: gzip\r\nContent-Type: application/octet-stream\r\n"
            for _ in range(30):
                a = base.ask(port, base.contribute(b"POST", b"v1/chunks", key, len(packed), extra, packed))
                if base.status(a) != 429:
                    return base.status(a)
                time.sleep(float(base.header(a, b"retry-after") or b"1"))
            return 429

        def get(path, host=b"test", extra=b""):
            return base.ask(port, b"GET " + path.encode() + b" HTTP/1.1\r\nHost: " + host + b"\r\n" + extra + b"\r\n")

        def manifest(view, level=0, host=b"test"):
            a = get(f"/api/blocks/{level}/{LAYER.format(view)}/0%2C0.json", host)
            return {(x, z): v for x, z, v in json.loads(base.body(a))["tiles"]} if base.status(a) == 200 else None

        def picture(view):
            a = get(f"/tiles/{LAYER.format(view)}/0%2C0.png")
            return base.body(a) if base.status(a) == 200 else None

        def wait_for(what, most=30):
            until = time.time() + most
            while time.time() < until:
                if what():
                    return True
                time.sleep(0.2)
            return False

        seen = int(time.time() * 1000) - 60_000
        check("a chunk is taken", upload(live_test.body("minecraft:stone", 0, seen)) == 200)
        check("it is drawn by day and night", wait_for(lambda: picture("day") and picture("night")))

        # Which tiles there are: /api/layers says how many and where; the manifests which and what version.
        layers = json.loads(base.body(get("/api/layers")))
        day_layer = next(l for l in layers if l["path"] == LAYER.format("day").split("/"))
        check("/api/layers counts the tiles and boxes them", day_layer.get("count") == 1 and day_layer.get("box") == [0, 0, 0, 0], day_layer)
        config = json.loads(base.body(get("/api/config")))
        check("/api/config says where tiles load from", config == {"tiles": "https://tiles.test"}, config)

        a = get(f"/api/blocks/0/{LAYER.format('day')}/0%2C0.json")
        day = manifest("day")
        version = hashlib.sha256(picture("day")).hexdigest()[:12]
        check("the manifest lists the tile with a hash of its picture", day == {(0, 0): version}, (day, version))
        check("a manifest is checked each time", base.header(a, b"cache-control") == b"no-cache")
        tag = base.header(a, b"etag")
        b = get(f"/api/blocks/0/{LAYER.format('day')}/0%2C0.json", extra=b"If-None-Match: " + (tag or b"") + b"\r\n")
        check("an unchanged manifest answers 304", base.status(b) == 304, base.status(b))
        check("a manifest of nothing is empty", json.loads(base.body(get(f"/api/blocks/0/{LAYER.format('day')}/5%2C5.json")))["tiles"] == [])
        far = json.loads(base.body(get(f"/api/blocks/6/{LAYER.format('day')}/0%2C0.json")))["tiles"]
        check("a thumbnail level has a manifest too", len(far) == 1 and far[0][:2] == [0, 0], far)

        # Tiles: kept for good when asked for with their version, checked otherwise.
        a = get(f"/tiles/{LAYER.format('day')}/0%2C0.png?v={version}")
        check("a tile at its version may be kept for good", base.header(a, b"cache-control") == b"public, max-age=31536000, immutable", base.header(a, b"cache-control"))
        for asked in ("", "?v=000000000000"):
            a = get(f"/tiles/{LAYER.format('day')}/0%2C0.png{asked}")
            check(f"a tile asked for {'without' if not asked else 'at an old'} version is checked", base.header(a, b"cache-control") == b"no-cache")
        a = get(f"/thumbs/6/{LAYER.format('day')}/0%2C0.png?v={far[0][2]}")
        check("a thumbnail at its version may be kept for good", base.status(a) == 200 and base.header(a, b"cache-control") == b"public, max-age=31536000, immutable", base.header(a, b"cache-control"))

        # The tiles host.
        for path, wanted in [(f"/tiles/{LAYER.format('day')}/0%2C0.png?v={version}", 200), (f"/thumbs/6/{LAYER.format('day')}/0%2C0.png", 200),
                             (f"/api/blocks/0/{LAYER.format('day')}/0%2C0.json", 200), ("/", 404), ("/api/layers", 404), ("/api/events", 404),
                             ("/api/history", 404), ("/index.html", 404), ("/api/config", 404)]:
            a = get(path, b"tiles.test")
            check(f"the tiles host answers {wanted} for {path.split('?')[0]}", base.status(a) == wanted, base.status(a))
            if wanted == 200:
                check(f"... for {PAGE} to use", base.header(a, b"access-control-allow-origin") == PAGE.encode())
        check("the tiles host's port does not matter", base.status(get("/api/layers", b"tiles.test:443")) == 404)
        check("the map's own host still answers", base.status(get("/api/layers", b"map.test")) == 200)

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

        # The same chunk again, seen later: drawn again, the same picture, the same version.
        night = manifest("night")
        drawn = os.path.join(data, "drawn", "test", "overworld", "day", "0,0.png")
        before = os.stat(drawn).st_mtime_ns
        check("the same chunk again is taken", upload(live_test.body("minecraft:stone", 0, seen + 1000)) == 200)
        wait_for(lambda: os.stat(drawn).st_mtime_ns != before, 20)
        time.sleep(1)
        check("drawn again the same, a tile keeps its version", manifest("day") == day and manifest("night") == night, (day, manifest("day")))

        # A changed chunk: new versions by day and night, told live with the thumbnails'.
        events.clear()
        check("a changed chunk is taken", upload(live_test.body("minecraft:sand", 0, seen + 2000)) == 200)
        check("its manifests change by day and night together",
              wait_for(lambda: manifest("day") != day and manifest("night") != night, 30), (manifest("day"), manifest("night")))
        new_day = manifest("day")[(0, 0)]
        check("the new version is the new picture's hash", new_day == hashlib.sha256(picture("day")).hexdigest()[:12])
        told = lambda kind: [e for e in events if e["view"]["kind"] == kind and e["x"] == 0 and e["z"] == 0]
        check("both are announced", wait_for(lambda: told("day") and told("night"), 45), events)
        if told("day"):
            e = told("day")[-1]
            check("the announcement has the new version", e["v"] == new_day and e["vs"][0] == new_day, e)
            check("... and those of the thumbnails over it", len(e["vs"]) == 7 and all(e["vs"]), e["vs"])
            check("... the same as their manifests", e["vs"][6] == manifest("day", 6)[(0, 0)], (e["vs"][6], manifest("day", 6)))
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
