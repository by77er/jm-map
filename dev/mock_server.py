"""A stand-in for the Rattle server, for testing the viewer and the tunnel end to end.

Serves the same routes as src/main.rs from fake JourneyMap data that it generates: a few
checkerboard tiles, two waypoints, and the real screenshot log if COORDS_FILE points at it.

    python3 dev/mock_server.py            # http://127.0.0.1:8095
"""

import json
import os
import struct
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
WEB = Path(os.environ.get("WEB_ROOT", ROOT / "web"))
PKG = Path(os.environ.get("PKG_ROOT", WEB / "pkg"))
COORDS = Path(os.environ.get("COORDS_FILE", "/mnt/c/Users/bit/Claude/minecraft-coordinates.json"))
PORT = int(os.environ.get("PORT", "8095"))
DIMENSIONS = {"Overworld": "minecraft:overworld", "Nether": "minecraft:the_nether", "End": "minecraft:the_end"}
LAYER = ["mp", "Test Realm", "overworld", "day"]
# Regions around the logged screenshot spots, so their pins land on tiles.
TILES = [(x, z) for x in range(-16, -2) for z in range(-6, 0)]


def png(seed: int) -> bytes:
    size = 512
    rows = bytearray()
    for y in range(size):
        rows.append(0)
        for x in range(size):
            light = ((x // 64) + (y // 64) + seed) % 2
            rows += bytes((60 + 40 * light, 110 + 50 * light, 60 + 30 * light))
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", size, size, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(bytes(rows), 6)) + chunk(b"IEND", b""))


TILE_BYTES = [png(0), png(1)]
# Stand-in thumbnails: a finer checkerboard at each level, as a real shrunk tile would look.
THUMB_BYTES = [png(0)] + [png(level) for level in range(1, 7)]


def coords():
    if not COORDS.exists():
        return []
    out = []
    for e in json.loads(COORDS.read_text(encoding="utf-8"))["screenshots"]:
        if "x" in e:
            out.append({"shot": e["screenshot"], "dim": DIMENSIONS.get(e["dimension"], e["dimension"]), "biome": e["biome"] or "—",
                        "x": e["x"], "y": e["y"], "z": e["z"], "notes": e["notes"]})
    return out


class Handler(BaseHTTPRequestHandler):
    def send(self, status, kind, body):
        # The same ETag scheme as src/main.rs: FNV-1a 64 of the body, weak and strong forms alike.
        tag = None
        if status == 200:
            h = 0xcbf29ce484222325
            for b in body:
                h = ((h ^ b) * 0x100000001b3) & 0xFFFFFFFFFFFFFFFF
            tag = '"%016x"' % h
            asked = [t.strip().removeprefix("W/") for t in self.headers.get("If-None-Match", "").split(",")]
            if tag in asked or "*" in asked:
                self.send_response(304)
                self.send_header("ETag", tag)
                self.send_header("Cache-Control", "no-cache")
                self.end_headers()
                return
        self.send_response(status)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-cache")
        if tag:
            self.send_header("ETag", tag)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        path = self.path.split("?")[0]
        statics = {"/": ("index.html", "text/html; charset=utf-8"),
                   "/index.html": ("index.html", "text/html; charset=utf-8"),
                   "/pkg/viewer.js": ("pkg/viewer.js", "text/javascript; charset=utf-8"),
                   "/pkg/viewer_bg.wasm": ("pkg/viewer_bg.wasm", "application/wasm"),
                   "/style.css": ("style.css", "text/css; charset=utf-8")}
        if path in statics:
            name, kind = statics[path]
            file = PKG / name[4:] if name.startswith("pkg/") else WEB / name
            return self.send(200, kind, file.read_bytes())
        if path == "/api/layers":
            return self.send(200, "application/json", json.dumps([{
                "path": LAYER, "world": {"id": "mp/Test Realm", "name": "Test Realm"},
                "dimension": {"id": "minecraft:overworld", "path": LAYER[:3]}, "view": {"kind": "day"}, "tiles": TILES}]).encode())
        if path == "/api/waypoints":
            points = [{"world": "mp/Test Realm", "name": "Allay cage", "x": -3489, "y": 82, "z": -1028,
                       "color": 0x33CCFF, "dims": ["minecraft:overworld"]},
                      {"world": "mp/Test Realm", "name": "Desert", "x": -7994, "y": 64, "z": -2703,
                       "color": 0xFFAA00, "dims": ["minecraft:overworld"]}]
            return self.send(200, "application/json", json.dumps(points).encode())
        if path == "/api/coords":
            return self.send(200, "application/json", json.dumps(coords()).encode())
        if path.startswith("/tiles/"):
            name = path.rsplit("/", 1)[-1].replace("%2C", ",")
            try:
                x, z = (int(v) for v in name[:-4].split(","))
            except ValueError:
                return self.send(404, "text/plain", b"no such tile\n")
            if (x, z) in TILES:
                return self.send(200, "image/png", TILE_BYTES[(x + z) % 2])
            return self.send(404, "text/plain", b"no such tile\n")
        if path.startswith("/thumbs/"):
            parts = path.split("/")
            name = parts[-1].replace("%2C", ",")
            try:
                level = int(parts[2])
                x, z = (int(v) for v in name[:-4].split(","))
            except ValueError:
                return self.send(404, "text/plain", b"no such tile\n")
            n = 1 << level
            if any(tx // n == x and tz // n == z for tx, tz in TILES):
                return self.send(200, "image/png", THUMB_BYTES[min(level, len(THUMB_BYTES) - 1)])
            return self.send(404, "text/plain", b"no such tile\n")
        self.send(404, "text/plain", b"not found\n")


if __name__ == "__main__":
    print(f"mock jm-map on http://127.0.0.1:{PORT}", flush=True)
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
