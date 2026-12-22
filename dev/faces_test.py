#!/usr/bin/env python3
"""Tests play/faces.py `missing`: a friend who comes with the group code gets a face at its next run, and
one whose face can't be had is asked about again only after a growing wait. Mojang is a stand-in here.

    dev/faces_test.py BINARY
"""

import base64
import http.server
import json
import os
import shutil
import subprocess
import sys
import tempfile
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "..", "play"))
import faces as F  # noqa: E402
import http_test as base  # noqa: E402
from http_test import check  # noqa: E402

FACES_PY = os.path.join(HERE, "..", "play", "faces.py")


def skin(face):
    rows = []
    for y in range(64):
        row = bytearray()
        for x in range(64):
            row += bytes(face) + b"\xff" if 8 <= y < 16 and 8 <= x < 16 else b"\0\0\0\0"
        rows.append(bytes(row))
    return F.write_png(64, 64, rows)


# Who Mojang knows, and how often it was asked about each name.
PROFILES = {"Alex": "1" * 32}
SKINS = {"1" * 32: "aa" * 20}
ASKED = []


class Mojang(http.server.BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_GET(self):
        ASKED.append(self.path)
        last = self.path.split("/")[-1]
        body = None
        if self.path.startswith("/users/profiles/minecraft/") and last in PROFILES:
            body = json.dumps({"id": PROFILES[last], "name": last}).encode()
        elif self.path.startswith("/session/minecraft/profile/") and last in SKINS:
            url = "http://textures.minecraft.net/texture/" + SKINS[last]
            value = base64.b64encode(json.dumps({"textures": {"SKIN": {"url": url}}}).encode()).decode()
            body = json.dumps({"id": last, "properties": [{"name": "textures", "value": value}]}).encode()
        elif self.path.startswith("/texture/") and last == "aa" * 20:
            body = skin((200, 0, 0))
        self.send_response(200 if body else 404)
        self.end_headers()
        self.wfile.write(body or b"")


def run(binary):
    folder = tempfile.mkdtemp(prefix="jm-map-faces-test-")
    server = None
    fake = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Mojang)
    threading.Thread(target=fake.serve_forever, daemon=True).start()
    stand_in = f"http://127.0.0.1:{fake.server_port}"
    try:
        data = os.path.join(folder, "data")
        os.mkdir(data)
        code = base.setup(binary, data)
        port = base.free_port()
        server = base.start(binary, data, port)
        env = dict(os.environ, DATA_DIR=data, MOJANG_API=stand_in, MOJANG_SESSION=stand_in, MOJANG_TEXTURES=stand_in,
                   MOJANG_PAUSE="0")

        def missing():
            subprocess.run([sys.executable, FACES_PY, "missing"], env=env, capture_output=True, check=True)

        def hello(name):
            answer = base.ask(port, base.contribute(b"GET", b"v1/hello", None, None,
                                                    b"Authorization: Bearer " + code + b"\r\nX-Player: " + name + b"\r\n"))
            return base.status(answer)

        def face_of(name):
            for line in open(os.path.join(data, "uploads", "friends")).read().splitlines():
                parts = line.split("\t")
                if parts[4] == name:
                    return os.path.join(data, "faces", parts[0] + ".png")
            return None

        check("Alex comes with the group code", hello(b"Alex") == 200)
        check("Nobody_x comes too", hello(b"Nobody_x") == 200)
        missing()
        alex = face_of("Alex")
        check("Alex has a face at once", alex and os.path.exists(alex))
        answer = base.ask(port, base.get(b"/api/face/Alex.png"))
        check("the map serves it", base.status(answer) == 200, answer[:100])
        check("Nobody_x, whom Mojang doesn't know, has none", not os.path.exists(face_of("Nobody_x")))
        asked = len(ASKED)
        missing()
        check("a face that is there isn't fetched again, and a failure waits", len(ASKED) == asked, ASKED[asked:])
        # A minute later the failure is tried again, and Mojang knows the name now.
        failed = face_of("Nobody_x")[:-4] + ".failed"
        past = time.time() - 61
        os.utime(failed, (past, past))
        PROFILES["Nobody_x"] = "1" * 32
        missing()
        check("after a minute, it is tried again", os.path.exists(face_of("Nobody_x")))
        check("and the failure is forgotten", not os.path.exists(failed))
        # Twice failed: the wait is 2 minutes, so a minute later it still waits.
        check("Ghost comes", hello(b"Ghost") == 200)
        missing()
        failed = face_of("Ghost")[:-4] + ".failed"
        os.utime(failed, (past, past))
        missing()
        check("a second failure counts", open(failed).read() == "2")
        os.utime(failed, (past, past))
        asked = len(ASKED)
        missing()
        check("after two failures a minute isn't enough", len(ASKED) == asked, ASKED[asked:])
        past = time.time() - 121
        os.utime(failed, (past, past))
        missing()
        check("two minutes are", len(ASKED) > asked)
        check("the map server is still up", server.poll() is None)
    finally:
        fake.shutdown()
        if server is not None:
            server.terminate()
            server.wait(timeout=10)
        shutil.rmtree(folder, ignore_errors=True)
    print("FAILED" if base.FAILED else "all passed")
    sys.exit(1 if base.FAILED else 0)


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    run(os.path.abspath(sys.argv[1]))


if __name__ == "__main__":
    main()
