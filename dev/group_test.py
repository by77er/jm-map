#!/usr/bin/env python3
"""Tests the group code: one key that everyone uploads with, saying who they are in X-Player.

    dev/group_test.py BINARY FRONT_BINARY

The map server is asked over plain HTTP as dev/http_test.py does, and gRPC through the front end as dev/grpc_test.py does
(with h2 on PYTHONPATH). Everything is deleted at the end.
"""

import gzip
import json
import os
import re
import shutil
import socket
import stat
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import grpc_test as g  # noqa: E402
import http_test as base  # noqa: E402
import tls_test  # noqa: E402
from http_test import check  # noqa: E402


def cli(binary, data, *words):
    done = subprocess.run([binary, *words], capture_output=True, text=True, env=dict(os.environ, DATA_DIR=data))
    return done.returncode, done.stdout + done.stderr


def run(binary, front_binary):
    folder = tempfile.mkdtemp(prefix="jm-map-group-test-")
    server = front = None
    try:
        ca, cert, keyfile = tls_test.make_certs(folder)
        data = os.path.join(folder, "data")
        os.mkdir(data)
        base.setup(binary, data)
        port, plain, inner = base.free_port(), base.free_port(), base.free_port()
        server = base.start(binary, data, plain, {"FRONT_PORT": str(inner)})
        log = open(os.path.join(folder, "front.log"), "wb")
        front = subprocess.Popen([front_binary], stdout=log, stderr=log, env=dict(
            os.environ, FRONT_LISTEN=f"127.0.0.1:{port}", FRONT_CERT=cert, FRONT_KEY=keyfile, FRONT_BACKEND=f"127.0.0.1:{inner}"))
        for _ in range(100):
            try:
                socket.create_connection(("127.0.0.1", port), timeout=1).close()
                break
            except OSError:
                time.sleep(0.1)

        def ask(method, path, key, player=None, body=b"", extra=b""):
            extra = b"Authorization: Bearer " + key + b"\r\n" + extra
            if player is not None:
                extra += b"X-Player: " + player.encode() + b"\r\n"
            answer = base.ask(plain, base.contribute(method, path, None, len(body) if method != b"GET" else None, extra, body))
            text = base.body(answer)
            return base.status(answer), (json.loads(text) if text.startswith(b"{") else None)

        def hello(key, player=None):
            return ask(b"GET", b"v1/hello", key, player)

        def friends():
            return cli(binary, data, "friends", "list")[1]

        rc, said = cli(binary, data, "group-code", "off")
        rc, said = cli(binary, data, "group-code", "show")
        check("show: none", rc == 0 and "no group code" in said, said)
        rc, said = cli(binary, data, "group-code", "new")
        path = os.path.join(data, "uploads", "keys", "group-code.txt")
        check("new: made", rc == 0 and os.path.exists(path) and path in said, said)
        code = open(path).read().strip()
        check("new: its form", re.fullmatch(r"smg_[A-Za-z0-9_-]{43}", code) is not None, code[:4])
        check("new: only the owner may read it", stat.S_IMODE(os.stat(path).st_mode) & 0o077 == 0)
        check("new: stored hashed", code[4:] not in open(os.path.join(data, "uploads", "group")).read())
        check("new: not printed", code not in said)
        rc, said = cli(binary, data, "group-code", "show")
        check("show: there is one", "There is a group code" in said and path in said and code not in said, said)
        group = code.encode()

        s, b = hello(group, "Steve")
        check("hello with the group code and a name", s == 200 and b["name"] == "Steve", (s, b))
        check("Steve is on the list", "Steve" in friends(), friends())
        s, b = hello(group, "steve")
        check("the same player, whatever the case", s == 200 and b["name"] == "Steve" and friends().count("Steve") == 1, (s, b, friends()))
        s, b = hello(group)
        check("no name: 401", s == 401 and b["error"] == "bad_key", (s, b))
        s, b = hello(group, "not a name")
        check("not a Minecraft name: 401", s == 401, (s, b))
        s, b = hello(group, "a" * 17)
        check("too long a name: 401", s == 401, (s, b))
        s, b = hello(b"smg_" + b"A" * 43, "Steve")
        check("a wrong group code: 401", s == 401, (s, b))
        with open(os.path.join(data, "uploads", "friends"), "a") as f:
            f.write("abcdefgh\t" + "0" * 64 + "\t1\tactive\tby73\n")
        s, b = hello(group, "BY73")
        check("an old friend's line: the group code works", s == 200 and b["name"] == "by73", (s, b))
        s, b = hello(group, "Bob")
        listed = open(os.path.join(data, "uploads", "friends")).read()
        check("Bob comes, and the old line keeps its id but not its hash", s == 200 and "abcdefgh\tgroup\t1\tactive\tby73" in listed and "0" * 64 not in listed, (s, b))
        place = json.dumps({"dimension": "minecraft:overworld", "x": 5, "y": 64, "z": 6, "yaw": 0}).encode()
        s, _ = ask(b"POST", b"v1/position", group, "Alex", place, b"Content-Type: application/json\r\n")
        check("a position with the group code", s == 204, s)
        listed = subprocess.run([binary, "players", "list"], capture_output=True, text=True, env=dict(os.environ, DATA_DIR=data, PORT=str(plain))).stdout
        check("Alex is a player there", "Alex" in listed, listed)
        raw, _ = g.land(0, 0)
        s, b = ask(b"POST", b"v1/chunks", group, "Alex", gzip.compress(raw), b"Content-Encoding: gzip\r\nContent-Type: application/octet-stream\r\n")
        check("land with the group code", s == 200, (s, b))

        # gRPC, with the name in metadata.
        c = g.Connection(port, ca)
        try:
            stream = c.open("Hello", code, base.SERVER_CODE, extra=(("x-player", "Notch_2"),))
            c.send(stream, g.f_int(1, 2), end=True)
            c.wait(stream)
            replies = c.messages(stream)
            status, fields = c.status(stream)
            reply = g.parse(replies[0]) if replies else {}
            check("gRPC Hello with the group code", status == 0 and g.one(reply, 3) == b"Notch_2", (status, fields, reply))
        finally:
            c.close()

        rc, said = cli(binary, data, "friends", "remove", "Steve")
        check("remove Steve", rc == 0, said)
        s, b = hello(group, "Steve")
        check("Steve is kept out", s == 401, (s, b))
        rc, said = cli(binary, data, "friends", "remove", "ALEX")
        check("remove, whatever the case", rc == 0 and hello(group, "alex")[0] == 401, said)
        rc, said = cli(binary, data, "friends", "remove", "Herobrine")
        check("keep out a name that hasn't come", rc == 0 and hello(group, "herobrine")[0] == 401, said)
        rc, said = cli(binary, data, "friends", "remove", "no such name")
        check("remove: not a Minecraft name", rc == 1, said)
        check("friends add is gone", cli(binary, data, "friends", "add", "Ann")[0] == 2)
        check("the list holds no hashes", all(l.split("\t")[1] == "group" for l in open(os.path.join(data, "uploads", "friends")).read().splitlines()))
        check("Bob still gets in", hello(group, "Bob")[0] == 200)

        rc, said = cli(binary, data, "group-code", "new")
        check("a new code: the old one stops", hello(group, "Bob")[0] == 401)
        new = open(path).read().strip().encode()
        check("a new code: it works", hello(new, "Bob")[0] == 200)
        rc, said = cli(binary, data, "group-code", "off")
        check("off", rc == 0 and not os.path.exists(path) and hello(new, "Bob")[0] == 401, said)
        check("the map server is still up", server.poll() is None)
        check("the front end is still up", front.poll() is None)
    finally:
        for p in (front, server):
            if p is not None:
                p.terminate()
                try:
                    p.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    p.kill()
        shutil.rmtree(folder, ignore_errors=True)
    print("FAILED" if base.FAILED else "all passed")
    sys.exit(1 if base.FAILED else 0)


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    run(os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2]))


if __name__ == "__main__":
    main()
