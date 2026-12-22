#!/usr/bin/env python3
"""Tests the location history (src/history.rt): what is kept of players' positions, the breaks in
their paths, reading it, when they were online (periods.json), each line told live on /api/events,
deleting one's own, and deleting days older than HISTORY_DAYS, and only then.

    dev/history_test.py BINARY

Takes about a minute, as a player only counts as gone after 30 seconds without a position.
Everything is deleted at the end.
"""

import json
import os
import re
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import http_test as base  # noqa: E402
from http_test import check  # noqa: E402


def run(binary):
    data = tempfile.mkdtemp(prefix="jm-map-history-test-")
    server = None
    try:
        key = base.setup(binary, data)
        land = os.path.join(data, "uploads", "land", base.SERVER_CODE, "history", "zzzzzzzz")
        os.makedirs(land)
        for day in ("2020-01-01", "2099-01-01"):
            with open(os.path.join(land, day + ".txt"), "w") as f:
                f.write("P 0 overworld 0 0 0\n")
        port = base.free_port()
        server = base.start(binary, data, port, {"HISTORY_DAYS": "90"})

        def post(player, dimension, x, y, z, died=False):
            place = {"dimension": "minecraft:" + dimension, "x": x, "y": y, "z": z, "yaw": 0}
            if died:
                place["died"] = True
            body = json.dumps(place).encode()
            extra = b"Authorization: Bearer " + key + b"\r\nX-Player: " + player + b"\r\n"
            return base.status(base.ask(port, base.contribute(b"POST", b"v1/position", None, len(body), extra, body)))

        def gone(player):
            extra = b"Authorization: Bearer " + key + b"\r\nX-Player: " + player + b"\r\n"
            return base.status(base.ask(port, base.contribute(b"DELETE", b"v1/position", None, None, extra)))

        def get(path, extra=b""):
            a = base.ask(port, base.get(path, extra))
            return base.status(a), base.body(a), a

        def lines(name, day):
            code, text, _ = get(b"/api/history/" + name + b"/" + day.encode() + b".txt")
            return code, [line.split() for line in text.decode().splitlines()] if code == 200 else []

        def kinds(rows):
            return [r[0] if r[0] == "P" else "B:" + r[2] for r in rows]

        # Every line recorded is told live, as the page's timeline grows from them.
        told = []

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
                    if one.startswith(b"event: history"):
                        told.append(json.loads(one.split(b"data: ", 1)[1]))

        threading.Thread(target=listen, daemon=True).start()
        time.sleep(1)

        today = time.strftime("%Y-%m-%d", time.gmtime())
        check("a position is taken", post(b"tester", "overworld", 0, 64, 0) == 204)
        code, text, a = get(b"/api/history")
        listed = json.loads(text) if code == 200 else {}
        check("the list is public", code == 200, a[:300])
        check("the list has the player and today", {"name": "tester", "days": [today]} in listed.get("players", []), listed)
        code, rows = lines(b"tester", today)
        check("a day is public, as text", code == 200 and kinds(rows) == ["P"], rows)
        check("a place line: time, dimension, x y z", rows and rows[0][2:] == ["overworld", "0", "64", "0"] and abs(int(rows[0][1]) / 1000 - time.time()) < 10, rows)

        time.sleep(2.1)
        post(b"tester", "overworld", 20, 64, 0)
        post(b"tester", "overworld", 21, 64, 0)
        code, rows = lines(b"tester", today)
        check("a move of 16 blocks is kept, and not again within 2 s", kinds(rows) == ["P", "P"], rows)
        time.sleep(2.1)
        post(b"tester", "overworld", 1000, 64, 0)
        post(b"tester", "the_nether", 125, 64, 0)
        post(b"tester", "overworld", 0, 70, 0, died=True)
        gone(b"tester")
        post(b"tester", "overworld", 5, 70, 5)
        code, rows = lines(b"tester", today)
        expected = ["P", "P", "P", "B:teleport", "P", "B:dimension", "P", "B:died", "P", "B:offline", "P"]
        check("breaks: teleport, dimension, died, offline", kinds(rows) == expected, kinds(rows))
        check("the place before a teleport is kept", rows[2][2:] == ["overworld", "21", "64", "0"] and rows[4][3] == "1000", rows)
        check("the Nether's place", rows[6][2:] == ["the_nether", "125", "64", "0"], rows)

        time.sleep(1.5)
        mine = [e["line"] for e in told if e.get("name") == "tester"]
        check("each line is told live, as kept", mine == [" ".join(r) for r in rows], (mine, rows))
        code, text, _ = get(b"/api/history/tester/periods.json")
        periods = json.loads(text).get("periods", []) if code == 200 else []
        first, last = int(rows[0][1]), int(rows[-1][1])
        check("periods.json: online until offline, then again", code == 200 and len(periods) == 2 and periods[0][0] == first and periods[1][1] == last and periods[0][1] <= periods[1][0], periods)
        code, _, _ = get(b"/api/history/nobody/periods.json")
        check("periods of someone without a history is 404", code == 404)

        code, text, _ = get(b"/api/history/nobody/" + today.encode() + b".txt")
        check("someone without a history is 404", code == 404)
        for bad in (b"/api/history/tester/2026-1-1.txt", b"/api/history/tester/../x.txt", b"/api/history/te%20ster/" + today.encode() + b".txt", b"/api/history/tester/" + today.encode()):
            code, _, _ = get(bad)
            check(f"{bad.decode()} is 404", code == 404)

        post(b"other", "the_end", 100, 50, 100)
        # Offline after 30 seconds without a position, written then without waiting for a minute.
        time.sleep(32)
        folder = os.path.join(data, "uploads", "land", base.SERVER_CODE, "history")
        written = {}
        for friend in os.listdir(folder):
            path = os.path.join(folder, friend, today + ".txt")
            if os.path.exists(path):
                written[friend] = [line.split() for line in open(path).read().splitlines()]
                check("a day file only the owner may read", os.stat(path).st_mode & 0o077 == 0)
        others = [rows for rows in written.values() if rows and rows[0][2] == "the_end"]
        check("quiet for 30 s: the piece ends, and it is written", len(others) == 1 and kinds(others[0]) == ["P", "B:offline"], written)
        testers = [rows for rows in written.values() if rows and rows[0][2] == "overworld"]
        check("all of a quiet player is written", len(testers) == 1 and kinds(testers[0]) == expected + ["B:offline"], written)
        check("days older than HISTORY_DAYS are deleted", not os.path.exists(os.path.join(land, "2020-01-01.txt")))
        check("newer days stay", os.path.exists(os.path.join(land, "2099-01-01.txt")))

        # Deleting needs the friend signed in on the page, and touches only their own.
        page = b"Host: 127.0.0.1:%d\r\nOrigin: http://127.0.0.1:%d\r\n" % (port, port)

        def delete(path, cookie=b""):
            raw = b"DELETE " + path + b" HTTP/1.1\r\n" + page + cookie + b"\r\n"
            return base.status(base.ask(port, raw))

        check("deleting without signing in is 401", delete(b"/api/history") == 401)
        check("deleting from another site is 403", base.status(base.ask(port, b"DELETE /api/history HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: https://evil.test\r\n\r\n")) == 403)
        extra = b"Authorization: Bearer " + key + b"\r\nX-Player: tester\r\n"
        a = base.ask(port, base.contribute(b"POST", b"v1/sign-in", None, 0, extra))
        secret = json.loads(base.body(a))["path"].split("#", 1)[1]
        body = json.dumps({"secret": secret}).encode()
        a = base.ask(port, b"POST /api/account/sign-in HTTP/1.1\r\n" + page + b"Content-Type: application/json\r\nContent-Length: %d\r\n\r\n" % len(body) + body)
        cookie = re.search(rb"Set-Cookie: (__Host-session=[^;]+)", a, re.I)
        check("signed in", base.status(a) == 200 and cookie is not None, a[:300])
        cookie = b"Cookie: " + cookie.group(1) + b"\r\n"
        check("a bad day is not deleted", delete(b"/api/history/yesterday", cookie) in (404, 405))
        post(b"tester", "overworld", 50, 70, 50)
        check("deleting one day is 204", delete(b"/api/history/" + today.encode(), cookie) == 204)
        code, rows = lines(b"tester", today)
        check("the day is gone, also what waited", code == 404, rows)
        code, rows = lines(b"other", today)
        check("someone else's day stays", code == 200 and rows, rows)
        post(b"tester", "overworld", 60, 70, 60)
        check("deleting all is 204", delete(b"/api/history", cookie) == 204)
        code, text, _ = get(b"/api/history")
        names = [p["name"] for p in json.loads(text)["players"]]
        check("the list no longer has them", names == ["other"], names)

        # What waits is written when the server stops.
        post(b"other", "the_end", 300, 50, 300)
        server.send_signal(signal.SIGTERM)
        server.wait(timeout=15)
        server = None
        files = [os.path.join(folder, f, today + ".txt") for f in os.listdir(folder) if os.path.exists(os.path.join(folder, f, today + ".txt"))]
        text = "".join(open(f).read() for f in files)
        check("stopping writes what waits", " the_end 300 50 300" in text, text)

        done = subprocess.run([binary, "friends", "remove", "other", "--erase"], capture_output=True, text=True, env=dict(os.environ, DATA_DIR=data))
        left = [f for f in os.listdir(folder) if f != "zzzzzzzz"]
        check("friends remove --erase deletes their history", done.returncode == 0 and left == [], (done.stdout + done.stderr, left))

        # Without HISTORY_DAYS, nothing is ever deleted.
        old = os.path.join(land, "2001-01-01.txt")
        with open(old, "w") as f:
            f.write("P 0 overworld 0 0 0\n")
        server = base.start(binary, data, port)
        time.sleep(3)
        check("without HISTORY_DAYS old days stay", os.path.exists(old))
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
