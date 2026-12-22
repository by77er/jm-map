#!/usr/bin/env python3
"""Tests joining with the map's join code (src/join.rt, front/src/join.rt), against a stand-in for Mojang's session server.

    dev/join_test.py BINARY FRONT_BINARY

It starts both as dev/grpc_test.py does, and a stand-in for Mojang that answers hasJoined over TLS, with a certificate of
the same test authority, which the front end is told to trust (MOJANG_ROOTS). Joins are limited by address, so each part
of the test comes from an address of its own in 127.0.0.0/8. It asks with curl, over HTTP/2 and HTTP/1.1, and with gRPC
as dev/grpc_test.py does. Everything is deleted at the end.
"""

import hashlib
import http.server
import json
import os
import re
import shutil
import socket
import ssl
import stat
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import grpc_test as g  # noqa: E402
import http_test as base  # noqa: E402
import tls_test  # noqa: E402
from http_test import check  # noqa: E402

# The map's origin, as players' mods reach it.
ORIGIN = "https://map.test"


def sid_of(nonce, origin=ORIGIN):
    """The server ID that the mod makes of a nonce, for the map at `origin`."""
    return hashlib.sha256(f"sharedmap-join\n{origin}\n{nonce}".encode()).hexdigest()[:40]


# Who joined which server ID, as Mojang would know: (name in lower case, server ID) → (UUID, name).
JOINS = {}
# How the stand-in answers: "ok", "down" (500), or a name to say instead of the one asked about.
MODE = {"mode": "ok"}
ASKED = []


class Mojang(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        url = urllib.parse.urlsplit(self.path)
        query = dict(urllib.parse.parse_qsl(url.query))
        ASKED.append((url.path, query))
        if MODE["mode"] == "down":
            self.send_response(500)
            self.send_header("content-length", "0")
            self.end_headers()
            return
        found = JOINS.get((query.get("username", "").lower(), query.get("serverId", "")))
        if url.path != "/session/minecraft/hasJoined" or found is None:
            self.send_response(204)
            self.end_headers()
            return
        uuid, name = found
        if MODE["mode"] not in ("ok", "down"):
            name = MODE["mode"]
        body = json.dumps({"id": uuid, "name": name, "properties": []}).encode()
        self.send_response(200)
        self.send_header("content-type", "application/json; charset=utf-8")
        self.send_header("content-length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


def start_mojang(folder):
    ca, cert, key = tls_test.make_certs(folder, "mojang")
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Mojang)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(cert, key)
    server.socket = context.wrap_socket(server.socket, server_side=True)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, server.server_address[1]


class Client:
    """curl to the front end, from one address."""

    def __init__(self, port, ca, folder, source):
        self.port, self.ca, self.folder, self.source = port, ca, folder, source

    def post(self, path, body, version="--http2", headers=()):
        out, head = os.path.join(self.folder, "out"), os.path.join(self.folder, "head")
        args = ["curl", "-sS", version, "--cacert", self.ca, "--interface", self.source, "-o", out, "-D", head,
                "-w", "%{http_code}", "--max-time", "30", "-X", "POST", "-H", "content-type: application/json", "-H", "Expect:",
                "--data-binary", "@-"]
        for h in headers:
            args += ["-H", h]
        done = subprocess.run(args + [f"https://localhost:{self.port}/api/contribute/v1/{path}"], input=body,
                              capture_output=True)
        status = int(done.stdout or b"0")
        text = open(out, "rb").read() if os.path.exists(out) else b""
        fields = {}
        if os.path.exists(head):
            for line in open(head, "rb").read().decode("latin-1").splitlines()[1:]:
                if ":" in line:
                    k, v = line.split(":", 1)
                    fields[k.strip().lower()] = v.strip()
        for f in (out, head):
            if os.path.exists(f):
                os.remove(f)
        try:
            parsed = json.loads(text) if text else None
        except ValueError:
            parsed = None
        return status, parsed, fields

    def begin(self, code, name, **k):
        return self.post("join/begin", json.dumps({"code": code, "name": name}).encode(), **k)

    def finish(self, code, name, server_id, **k):
        return self.post("join", json.dumps({"code": code, "name": name, "nonce": server_id}).encode(), **k)

    def hello(self, key):
        done = subprocess.run(["curl", "-sS", "--http2", "--cacert", self.ca, "--interface", self.source, "-w", "\n%{http_code}",
                               "--max-time", "30", "-H", f"authorization: Bearer {key}", "-H", f"x-world: {base.SERVER_CODE}",
                               f"https://localhost:{self.port}/api/contribute/v1/hello"], capture_output=True)
        text, _, status = done.stdout.rpartition(b"\n")
        return int(status or b"0"), (json.loads(text) if text.startswith(b"{") else None)


def cli(binary, data, *words):
    done = subprocess.run([binary, *words], capture_output=True, text=True, env=dict(os.environ, DATA_DIR=data))
    return done.returncode, done.stdout + done.stderr


def friends(binary, data):
    return cli(binary, data, "friends", "list")[1]


def run(binary, front_binary):
    folder = tempfile.mkdtemp(prefix="jm-map-join-test-")
    server = front = mojang = None
    try:
        ca, cert, keyfile = tls_test.make_certs(folder)
        mojang, mojang_port = start_mojang(folder)
        data = os.path.join(folder, "data")
        os.mkdir(data)
        tester_key = base.setup(binary, data).decode()
        port, plain, inner = base.free_port(), base.free_port(), base.free_port()
        server = base.start(binary, data, plain, {"FRONT_PORT": str(inner)})
        log = open(os.path.join(folder, "front.log"), "wb")
        front = subprocess.Popen([front_binary], stdout=log, stderr=log, env=dict(
            os.environ, FRONT_LISTEN=f"127.0.0.1:{port}", FRONT_CERT=cert, FRONT_KEY=keyfile, FRONT_BACKEND=f"127.0.0.1:{inner}",
            MOJANG_ADDRESS=f"127.0.0.1:{mojang_port}", MOJANG_NAME="localhost", MOJANG_ROOTS=ca))
        for _ in range(100):
            try:
                socket.create_connection(("127.0.0.1", port), timeout=1).close()
                break
            except OSError:
                time.sleep(0.1)
        n = [10]

        def client():
            n[0] += 1
            return Client(port, ca, folder, f"127.0.0.{n[0]}")

        # The value that the mod's own test checks, so both make server IDs alike.
        check("the server ID's test value", sid_of("0" * 32, "https://map.bitcru.sh") == "fd96221c72fdccf474a3e3c90947ffb8d058a5f0")

        # No code yet.
        c = client()
        s, b, _ = c.begin("abcde-fghij-klmno-pqrst", "Steve")
        check("no code: 404 not_open", s == 404 and b and b.get("error") == "not_open", (s, b))
        code_rc, said = cli(binary, data, "join-code", "show")
        check("show: none", code_rc == 0 and "no join code" in said, said)

        # A code.
        rc, said = cli(binary, data, "join-code", "new", ORIGIN)
        path = os.path.join(data, "uploads", "keys", "join-code.txt")
        check("new: made", rc == 0 and os.path.exists(path) and path in said, said)
        code = open(path).read().strip()
        check("new: the code's form", re.fullmatch(r"[a-z2-7]{5}(-[a-z2-7]{5}){3}", code) is not None, code)
        check("new: only the owner may read it", stat.S_IMODE(os.stat(path).st_mode) & 0o077 == 0, oct(os.stat(path).st_mode))
        check("new: stored hashed", code.replace("-", "") not in open(os.path.join(data, "uploads", "join")).read())
        rc, said = cli(binary, data, "join-code", "show")
        check("show: there is one", rc == 0 and "There is a join code for https://map.test" in said and path in said, said)
        rc, said = cli(binary, data, "join-code", "new", "https://Map.test/")
        check("new: an origin not as the mod writes it is refused", rc != 0, said)
        check("the code isn't printed", code not in said and code.replace("-", "") not in said, said)

        # Wrong steps.
        c = client()
        s, b, _ = c.begin("aaaaa-bbbbb-ccccc-ddddd", "Steve")
        check("wrong code: 403 bad_code", s == 403 and b["error"] == "bad_code", (s, b))
        s, b, _ = c.begin(code, "not a name")
        check("bad name: 400 bad_body", s == 400 and b["error"] == "bad_body", (s, b))
        s, b, _ = c.post("join/begin", b"{")
        check("bad JSON: 400 bad_body", s == 400 and b["error"] == "bad_body", (s, b))

        # Steve joins, typing the code in his own way.
        c = client()
        typed = code.upper().replace("-", " ")
        s, b, _ = c.begin(typed, "steve")
        check("begin: 200", s == 200 and re.fullmatch(r"[0-9a-f]{32}", b.get("nonce", "")) and b.get("seconds") == 30, (s, b))
        sid = b["nonce"]
        s, b, _ = c.finish(typed, "steve", sid)
        check("not joined at Mojang: 403 not_joined", s == 403 and b["error"] == "not_joined", (s, b))
        check("Mojang was asked", ASKED and ASKED[-1][1] == {"username": "steve", "serverId": sid_of(sid)}, ASKED[-1:])
        JOINS[("steve", sid_of(sid))] = ("0123456789abcdef0123456789abcdef", "Steve")
        s, b, _ = c.finish(typed, "steve", sid)
        check("join: 200, with Mojang's spelling", s == 200 and b["name"] == "Steve" and re.fullmatch(r"smk_[a-z2-7]{8}_[A-Za-z0-9_-]{43}", b["key"]), (s, b))
        steve1 = b["key"]
        s, hello = c.hello(steve1)
        check("the key works", s == 200 and hello["name"] == "Steve", (s, hello))
        check("Steve is a friend", "Steve" in friends(binary, data), friends(binary, data))

        # A second join gives a second key, and the first still works.
        c = client()
        s, b, _ = c.begin(code, "Steve")
        sid2 = b["nonce"]
        JOINS[("steve", sid_of(sid2))] = ("0123456789abcdef0123456789abcdef", "Steve")
        s, b, _ = c.finish(code, "Steve", sid2, version="--http1.1")
        check("join again over HTTP/1.1: 200", s == 200 and b["name"] == "Steve", (s, b))
        steve2 = b["key"]
        check("a new key", steve2 != steve1 and steve2.split("_")[1] == steve1.split("_")[1], (steve1[:13], steve2[:13]))
        check("both keys work", c.hello(steve1)[0] == 200 and c.hello(steve2)[0] == 200)
        check("still one Steve", friends(binary, data).count("Steve") == 1, friends(binary, data))

        # Someone with the code claims Steve's name at once: they get a server ID of their own, which
        # Mojang never heard of.
        c = client()
        s, b, _ = c.begin(code, "Steve")
        check("each begin has its own server ID", b["nonce"] != sid2, (b, sid2))
        s, b, _ = c.finish(code, "Steve", b["nonce"])
        check("claiming another's name: 403 not_joined", s == 403 and b["error"] == "not_joined", (s, b))
        # A server ID made for another name, or made up.
        s, b, _ = c.begin(code, "Alex")
        JOINS[("steve", sid_of(b["nonce"]))] = ("0123456789abcdef0123456789abcdef", "Steve")
        s, b2, _ = c.finish(code, "Steve", b["nonce"])
        check("another name's server ID: 403 not_joined", s == 403 and b2["error"] == "not_joined", (s, b2))
        s, b2, _ = c.finish(code, "Steve", "0" * 32)
        check("a made-up server ID: 403 not_joined", s == 403 and b2["error"] == "not_joined", (s, b2))

        # A look-alike map passes on a nonce from this one: the player joins a server ID for the
        # look-alike's origin, which proves nothing here.
        c = client()
        s, b, _ = c.begin(code, "Steve")
        JOINS[("steve", sid_of(b["nonce"], "https://look-alike.test"))] = ("0123456789abcdef0123456789abcdef", "Steve")
        s, b2, _ = c.finish(code, "Steve", b["nonce"])
        check("a relayed nonce: 403 not_joined", s == 403 and b2["error"] == "not_joined", (s, b2))

        # Mojang names someone else.
        c = client()
        s, b, _ = c.begin(code, "Alex")
        JOINS[("alex", sid_of(b["nonce"]))] = ("fedcba9876543210fedcba9876543210", "Alex")
        MODE["mode"] = "Herobrine"
        s, b2, _ = c.finish(code, "Alex", b["nonce"])
        MODE["mode"] = "ok"
        check("Mojang named another: 403 not_joined", s == 403 and b2["error"] == "not_joined", (s, b2))
        check("Herobrine wasn't added", "Herobrine" not in friends(binary, data))
        # Mojang is down.
        MODE["mode"] = "down"
        s, b2, _ = c.finish(code, "Alex", b["nonce"])
        MODE["mode"] = "ok"
        check("Mojang down: 503 unavailable", s == 503 and b2["error"] == "unavailable", (s, b2))

        # A friend added by hand keeps their name and key, and gets one more.
        c = client()
        s, b, _ = c.begin(code, "Tester")
        JOINS[("tester", sid_of(b["nonce"]))] = ("11111111111111111111111111111111", "Tester")
        s, b, _ = c.finish(code, "Tester", b["nonce"])
        check("a friend added by hand: 200, their name kept", s == 200 and b["name"] == "tester", (s, b))
        check("their old key still works", c.hello(tester_key)[0] == 200)
        check("and the new one", c.hello(b["key"])[0] == 200)

        # Steve is taken off the map: his keys stop, and the code doesn't let him back.
        rc, said = cli(binary, data, "friends", "remove", "Steve", "--erase")
        check("remove Steve", rc == 0, said)
        check("his keys stop", c.hello(steve1)[0] == 401 and c.hello(steve2)[0] == 401)
        c = client()
        s, b, _ = c.begin(code, "steve")
        JOINS[("steve", sid_of(b["nonce"]))] = ("0123456789abcdef0123456789abcdef", "Steve")
        s, b2, _ = c.finish(code, "steve", b["nonce"])
        check("removed: 403 removed", s == 403 and b2["error"] == "removed", (s, b2))
        rc, said = cli(binary, data, "join-code", "show")
        check("show: kept out", "steve" in said, said)
        cli(binary, data, "friends", "add", "Steve")
        s, b2, _ = c.finish(code, "steve", b["nonce"])
        check("added again: the code works for him", s == 200 and b2["name"] == "Steve", (s, b2))

        # Only the front end may say who joined.
        c = client()
        s, b, _ = c.begin(code, "Mallory")
        s, b2, _ = c.finish(code, "Mallory", b["nonce"], headers=("x-joined: 22222222222222222222222222222222 Mallory",))
        check("X-Joined from outside: ignored", s == 403 and b2["error"] == "not_joined", (s, b2))
        answer = base.ask(plain, b"POST /api/contribute/v1/join HTTP/1.1\r\nHost: t\r\nX-Joined: 22222222222222222222222222222222 Mallory\r\n"
                          b"Content-Type: application/json\r\nContent-Length: " + str(len(json.dumps({"code": code, "name": "Mallory", "nonce": b["nonce"]}))).encode()
                          + b"\r\n\r\n" + json.dumps({"code": code, "name": "Mallory", "nonce": b["nonce"]}).encode())
        check("X-Joined on the map's own port: refused", base.status(answer) == 400, answer[:200])
        check("Mallory wasn't added", "Mallory" not in friends(binary, data))

        # The limit by address: 6, then one each 10 s.
        c = client()
        statuses = [c.begin(code, "Steve")[0] for _ in range(7)]
        s, b, fields = c.begin(code, "Steve")
        check("the limit: 429 slow_down with Retry-After", statuses[:6] == [200] * 6 and s == 429 and b["error"] == "slow_down" and "retry-after" in fields, (statuses, s, b, fields))
        check("another address isn't slowed", client().begin(code, "Steve")[0] == 200)

        # A nonce lasts at least the 30 seconds it says (up to 60, by the window of time it falls in).
        c = client()
        s, b, _ = c.begin(code, "Slow")
        JOINS[("slow", sid_of(b["nonce"]))] = ("33333333333333333333333333333333", "Slow")
        time.sleep(28)
        s, b2, _ = c.finish(code, "Slow", b["nonce"])
        check("28 s later: 200", s == 200 and b2["name"] == "Slow", (s, b2))

        # gRPC, from 127.0.0.1.
        code_g, fields, reply = g.unary(port, ca, "BeginJoin", g.f_bytes(1, code.encode()) + g.f_bytes(2, b"Alex"), None, None)
        sid = g.one(reply or {}, 1, b"").decode()
        check("gRPC BeginJoin", code_g == 0 and len(sid) == 32 and g.one(reply, 2) == 30, (code_g, fields, reply))
        JOINS[("alex", sid_of(sid))] = ("fedcba9876543210fedcba9876543210", "Alex")
        code_g, fields, reply = g.unary(port, ca, "Join", g.f_bytes(1, code.encode()) + g.f_bytes(2, b"alex") + g.f_bytes(3, sid.encode()), None, None)
        key = (g.one(reply or {}, 2, b"")).decode()
        check("gRPC Join", code_g == 0 and g.one(reply, 1) == b"Alex" and key.startswith("smk_"), (code_g, fields, reply))
        check("gRPC's key works", client().hello(key)[0] == 200)
        code_g, fields, reply = g.unary(port, ca, "Join", g.f_bytes(1, b"aaaaa-bbbbb-ccccc-ddddd") + g.f_bytes(2, b"alex") + g.f_bytes(3, sid.encode()), None, None)
        check("gRPC wrong code: PERMISSION_DENIED bad_code", code_g == 7 and fields.get("sharedmap-error") == "bad_code", (code_g, fields))

        # The code changes; keys made with the old one keep working.
        cli(binary, data, "join-code", "new", ORIGIN)
        new_code = open(path).read().strip()
        c = client()
        check("a new code: the old one stops", new_code != code and c.begin(code, "Steve")[0] == 403)
        check("a new code: it works", c.begin(new_code, "Steve")[0] == 200)
        check("keys made with the old one still work", c.hello(key)[0] == 200)
        rc, said = cli(binary, data, "join-code", "off")
        check("off", rc == 0 and not os.path.exists(path) and c.begin(new_code, "Steve")[0] == 404, said)
        check("keys still work after off", c.hello(key)[0] == 200)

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
        if mojang is not None:
            mojang.shutdown()
        if base.FAILED:
            print("front end's log:\n" + open(os.path.join(folder, "front.log"), errors="replace").read()[-3000:])
        shutil.rmtree(folder, ignore_errors=True)
    print("FAILED" if base.FAILED else "all passed")
    sys.exit(1 if base.FAILED else 0)


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    run(os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2]))


if __name__ == "__main__":
    main()
