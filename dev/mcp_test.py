#!/usr/bin/env python3
"""Tests the MCP server (src/mcp.rt) end to end over HTTP: the transport (POST /mcp, JSON-RPC 2.0,
notifications, the refusals), the five tools on a chunk uploaded as the mod sends it, their caps,
and that `mark` needs a sign-in, by a bearer token from a sign-in link.

    dev/mcp_test.py BINARY

Everything is deleted at the end.
"""

import base64
import gzip
import json
import os
import shutil
import struct
import sys
import tempfile
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import http_test as base  # noqa: E402
from http_test import check  # noqa: E402


def s(text):
    b = text.encode()
    return struct.pack(">H", len(b)) + b


def chunk(seen):
    """Chunk 0, 0 of stone at height 64, with lava along its first row (z = 0)."""
    columns = b""
    for i in range(256):
        lava = i < 16
        columns += struct.pack(">HhhBBBB", 1 if lava else 0, 64, 64, 0, 15 if lava else 0, 2 if lava else 0, 3 if lava else 0)
    layer = struct.pack(">Bb", 0, 0) + b"\xff" * 32 + struct.pack(">H", 2) + s("minecraft:stone") + s("minecraft:lava") + bytes([1]) + s("minecraft:plains") + columns
    return b"SMC1" + s("minecraft:overworld") + struct.pack(">H", 1) + struct.pack(">iiqB", 0, 0, seen, 1) + layer


def run(binary):
    data = tempfile.mkdtemp(prefix="jm-map-mcp-test-")
    server = None
    try:
        key = base.setup(binary, data)
        port = base.free_port()
        server = base.start(binary, data, port, {"DRAW_QUIET": "0"})

        def post(body, extra=b"", content_type=b"application/json"):
            raw = b"POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: " + content_type + b"\r\nContent-Length: %d\r\n" % len(body) + extra + b"\r\n" + body
            return base.ask(port, raw)

        def rpc(method, params=None, extra=b"", id=1):
            message = {"jsonrpc": "2.0", "id": id, "method": method}
            if params is not None:
                message["params"] = params
            a = post(json.dumps(message).encode(), extra)
            return base.status(a), json.loads(base.body(a) or b"null")

        def call(name, args, extra=b""):
            code, answer = rpc("tools/call", {"name": name, "arguments": args}, extra)
            result = answer.get("result", {}) if answer else {}
            texts = [c["text"] for c in result.get("content", []) if c["type"] == "text"]
            images = [c for c in result.get("content", []) if c["type"] == "image"]
            text = texts[0] if texts else ""
            parsed = None
            if not result.get("isError"):
                try:
                    parsed = json.loads(text)
                except ValueError:
                    parsed = None
            return result.get("isError", True), parsed, text, images

        # The transport.
        code, answer = rpc("initialize", {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "test", "version": "1"}})
        result = answer.get("result", {})
        check("initialize answers with the asked version", code == 200 and result.get("protocolVersion") == "2025-06-18" and "tools" in result.get("capabilities", {}), answer)
        check("... and says what the map is", "only explored land" in result.get("instructions", ""))
        code, answer = rpc("initialize", {"protocolVersion": "1999-01-01"})
        check("an unknown version gets the newest", answer["result"]["protocolVersion"] == "2025-11-25", answer)
        a = post(b'{"jsonrpc":"2.0","method":"notifications/initialized"}')
        check("a notification is 202 with no body", base.status(a) == 202 and base.body(a) == b"", a[:200])
        code, answer = rpc("tools/list")
        tools = answer["result"]["tools"]
        check("five tools, each with a schema", [t["name"] for t in tools] == ["read", "find", "render", "people", "mark"] and all(t["inputSchema"]["type"] == "object" for t in tools), [t["name"] for t in tools])
        code, answer = rpc("ping")
        check("ping", answer.get("result") == {}, answer)
        code, answer = rpc("nothing/here")
        check("an unknown method is -32601", answer["error"]["code"] == -32601, answer)
        a = post(b"{not json")
        check("bad JSON is -32700", json.loads(base.body(a))["error"]["code"] == -32700, a[:200])
        a = post(b'[{"jsonrpc":"2.0","id":1,"method":"ping"}]')
        check("a batch is refused", json.loads(base.body(a))["error"]["code"] == -32600, a[:200])
        a = base.ask(port, b"GET /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
        check("GET is 405, allowing POST", base.status(a) == 405 and base.header(a, b"allow") == b"POST", a[:200])
        a = post(b'{"jsonrpc":"2.0","id":1,"method":"ping"}', content_type=b"text/plain")
        check("not JSON by type is 415", base.status(a) == 415, a[:200])
        a = post(b'{"jsonrpc":"2.0","id":1,"method":"ping"}', b"Origin: https://evil.test\r\n")
        check("another site's Origin is 403", base.status(a) == 403, a[:200])
        a = post(b'{"jsonrpc":"2.0","id":1,"method":"ping"}', b"Origin: http://127.0.0.1\r\n")
        check("its own Origin is fine", base.status(a) == 200, a[:200])

        # Land, as the mod sends it.
        seen = int(time.time() * 1000) - 60_000
        packed = gzip.compress(chunk(seen))
        a = base.ask(port, base.contribute(b"POST", b"v1/chunks", key, len(packed), b"Content-Encoding: gzip\r\nContent-Type: application/octet-stream\r\n", packed))
        check("a chunk is taken", base.status(a) == 200, a[:300])
        until = time.time() + 30
        while time.time() < until:
            if base.status(base.ask(port, base.get(b"/tiles/test/overworld/day/0%2C0.png"))) == 200:
                break
            time.sleep(0.2)

        error, info, text, _ = call("read", {})
        check("read with nothing is an overview", not error and info["dimensions"][0]["dimension"] == "overworld" and "as_of" in info, text[:300])
        error, got, text, _ = call("read", {"dimension": "overworld", "points": [[3, 0], [3, 5], [600, 600]]})
        points = got["points"] if got else []
        lava = points[0]["layers"][0] if points and points[0]["layers"] else {}
        check("read at a point: the lava, its depth and light, when seen", lava.get("block") == "lava" and lava.get("fluid") == "lava" and lava.get("fluid_depth") == 3 and lava.get("block_light") == 15 and "seen" in lava, text[:400])
        check("... stone beside it, at height 64", points[1]["layers"][0]["block"] == "stone" and points[1]["layers"][0]["height"] == 64, points[1:2])
        check("... and unexplored is said, not guessed", points[2]["layers"] == [] and "explored" in points[2], points[2:])
        error, got, text, _ = call("read", {"dimension": "overworld", "box": [0, 0, 15, 15], "cell": 16})
        cell = got["cells"][0] if got else {}
        check("read a box: one chunk-sized cell, all explored, 6% lava", cell.get("explored_pct") == 100 and cell.get("lava_pct") == 6 and cell.get("height") == [64, 64, 64], text[:400])
        error, got, text, _ = call("read", {"dimension": "overworld", "box": [0, 0, 15, 15], "flattest": {"window": 8}})
        flat = got.get("flattest") if got else None
        check("flattest: the one dry 8 x 8 square nearest the middle", flat == [{"box": [4, 4, 11, 11], "centre": [8, 8], "ground": [64, 64], "ground_range": 0}], text[-300:])
        error, got, text, _ = call("read", {"dimension": "overworld", "box": [0, 0, 15, 15], "flattest": {"window": 16}})
        check("flattest: none when every square touches the lava", got and got.get("flattest") == [] and "flattest_note" in got, text[-300:])
        error, _, text, _ = call("read", {"dimension": "overworld", "box": [0, 0, 15, 15], "flattest": {"window": 300}})
        check("flattest: a window over 256 is refused", error and "8 to 256" in text, text[:200])
        error, _, text, _ = call("read", {"dimension": "overworld", "box": [0, 0, 2000, 10]})
        check("a box over 1024 blocks is refused, saying the cap", error and "1024" in text, text)
        error, got, text, _ = call("read", {"dimension": "overworld", "from": [0, 8], "to": [15, 8]})
        check("read along a line", not error and len(got["line"]) == 16 and got["length"] == 15, text[:300])

        error, got, text, _ = call("find", {"dimension": "overworld", "x": 100, "z": 0, "radius": 200, "fluid": "lava"})
        near = got["nearest"] if got else []
        check("find lava: one cluster of 16 columns, west of the point", len(near) == 1 and near[0]["columns"] == 16 and near[0]["bearing"] == "west" and near[0]["extent"] == [0, 0, 15, 0] and near[0]["nearest_column"] == [15, 0] and near[0]["distance"] == 85, text[:500])
        check("find lava: its surface and depth", len(near) == 1 and near[0].get("fluid") == "lava" and near[0].get("fluid_surface") == [67, 67] and near[0].get("max_fluid_depth") == 3 and got.get("gap") == 2, text[:500])
        error, got, text, _ = call("find", {"dimension": "overworld", "x": 0, "z": 0, "blocks": ["stone"], "gap": 32})
        check("find with gap 32: one cluster", not error and len(got["nearest"]) == 1 and got["gap"] == 32, text[:300])
        error, _, text, _ = call("find", {"dimension": "overworld", "x": 0, "z": 0, "blocks": ["#village"]})
        check("a tag that is not Minecraft's is refused", error and "#portals" in text, text[:200])
        error, got, text, _ = call("find", {"dimension": "overworld", "x": 0, "z": 0, "blocks": ["#portals"]})
        check("a real tag works", not error and got["nearest"] == [], text[:200])
        error, _, text, _ = call("find", {"dimension": "overworld", "x": 0, "z": 0, "blocks": ["stone"], "gap": 33})
        check("find with gap 33 is refused", error and "1 to 32" in text, text[:200])
        error, got, text, _ = call("find", {"dimension": "overworld", "x": 0, "z": 0, "blocks": ["minecraft:st*"], "min_cluster": 300})
        check("min_cluster leaves out what is smaller", not error and got["nearest"] == [] and got["matching_columns"] == 240, text[:300])
        error, got, text, _ = call("find", {"dimension": "overworld", "x": 0, "z": 0, "biomes": ["plains"]})
        check("find a biome", not error and got["nearest"] and got["nearest"][0]["biome"] == "plains", text[:300])
        error, _, text, _ = call("find", {"dimension": "overworld", "x": 0, "z": 0, "radius": 5000, "fluid": "lava"})
        check("a radius over 2048 is refused", error and "2048" in text, text)
        error, got, text, _ = call("find", {"dimension": "overworld", "x": 0, "z": 0, "blocks": ["diamond_ore"]})
        check("nothing found says none seen, not none there", not error and "not none there" in got.get("note", ""), text[:300])

        error, got, text, images = call("render", {"dimension": "overworld", "x": 8, "z": 8, "size": 64, "highlights": [{"x": 3, "z": 0, "label": "lava"}]})
        png = base64.b64decode(images[0]["data"]) if images else b""
        width, height = struct.unpack(">II", png[16:24]) if len(png) > 24 else (0, 0)
        check("render gives a PNG and what it shows", images and images[0]["mimeType"] == "image/png" and png[:8] == b"\x89PNG\r\n\x1a\n" and (width, height) == (1024, 1024) and got["pixels_per_block"] == 16, text[:300])
        _, _, _, plain = call("render", {"dimension": "overworld", "x": 8, "z": 8, "size": 64, "waypoints": False})
        _, _, _, far = call("render", {"dimension": "overworld", "x": 8, "z": 8, "size": 64, "waypoints": False, "highlights": [{"x": 3000, "z": 8, "label": "far away"}]})
        check("render leaves out marks outside the picture", plain and far and plain[0]["data"] == far[0]["data"] and plain[0]["data"] != images[0]["data"])
        error, _, text, _ = call("render", {"dimension": "overworld", "x": 0, "z": 0, "size": 1024, "scale": 4})
        check("render over 2048 px is refused", error and "2048" in text, text)

        # People: where a friend who shares is, and their history.
        place = json.dumps({"dimension": "minecraft:overworld", "x": 5, "y": 64, "z": 5, "yaw": 0}).encode()
        a = base.ask(port, base.contribute(b"POST", b"v1/position", None, len(place), b"Authorization: Bearer " + key + b"\r\nX-Player: tester\r\n", place))
        check("a position is taken", base.status(a) in (200, 204), a[:200])
        error, got, text, _ = call("people", {})
        check("people now: the one sharing, with place", not error and [p["name"] for p in got["online_now"]] == ["tester"] and got["online_now"][0]["x"] == 5, text[:300])
        error, got, text, _ = call("people", {"players": ["tester"], "from": "1h"})
        events = got["players"][0]["events"] if got and got["players"] else []
        check("people with a range: joined, at the place", not error and events and events[0]["kind"] == "joined" and events[0]["place"]["x"] == 5, text[:400])
        error, _, text, _ = call("people", {"players": ["nobody"]})
        check("someone without history is said so", error and "nobody" in text, text)
        error, _, text, _ = call("people", {"from": "60d"})
        check("more than 31 days is refused", error and "31" in text, text)

        # mark: only with a sign-in.
        wp = {"action": "add", "name": "Lava pit", "dimension": "overworld", "x": 3, "z": 0, "color": "ff5500"}
        error, _, text, _ = call("mark", wp)
        check("mark without a sign-in is refused, saying how", error and "Bearer" in text, text)
        error, _, text, _ = call("mark", wp, b"Authorization: Bearer " + b"x" * 43 + b"\r\n")
        check("mark with a wrong token is refused", error, text)
        a = base.ask(port, base.contribute(b"POST", b"v1/sign-in", None, 0, b"Authorization: Bearer " + key + b"\r\nX-Player: tester\r\n"))
        secret = json.loads(base.body(a))["path"].split("#", 1)[1].encode()
        bearer = b"Authorization: Bearer " + secret + b"\r\n"
        error, got, text, _ = call("mark", wp, bearer)
        check("mark adds with a sign-in link's secret", not error and got["done"] == "added" and got["waypoint"]["name"] == "Lava pit", text)
        wid = got["waypoint"]["id"] if got else ""
        error, got, text, _ = call("mark", {"action": "edit", "id": wid, "name": "Lava pit (fenced)", "dimension": "overworld", "x": 3, "z": 0}, bearer)
        check("the same token works again, as a session", not error and got["done"] == "changed", text)
        error, got, text, _ = call("find", {"waypoint": "fenced"})
        check("find a waypoint by name", not error and [w["id"] for w in got["waypoints"]] == [wid], text)
        error, got, text, _ = call("mark", {"action": "delete", "id": wid}, bearer)
        check("mark deletes", not error and got["done"] == "deleted", text)
        error, got, text, _ = call("find", {"waypoint": "fenced"})
        check("... and it is gone", not error and got["waypoints"] == [], text)
    finally:
        if server is not None:
            server.kill()
        shutil.rmtree(data, ignore_errors=True)


def main():
    if len(sys.argv) != 2:
        print(__doc__)
        sys.exit(2)
    run(os.path.abspath(sys.argv[1]))
    if base.FAILED:
        print(f"{len(base.FAILED)} failed")
        sys.exit(1)
    print("all passed")


if __name__ == "__main__":
    main()
