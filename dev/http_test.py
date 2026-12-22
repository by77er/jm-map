#!/usr/bin/env python3
"""Tests the server over the network, as a client would: its pages, its API, live updates and uploads.

    dev/http_test.py BINARY [--dump FILE]

It starts BINARY with a new DATA_DIR in a temporary folder, a friend, a server on the list and uploads on, and
asks it a fixed list of requests over plain HTTP/1.1. Each answer is checked. With --dump, the raw answers are also
written to FILE, so that two builds can be compared byte for byte (the friend's key never goes into it).

The temporary folder, and the key in it, is deleted at the end.
"""

import gzip
import os
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import time

SERVER_CODE = "ab" * 32
FAILED = []


def check(what, ok, detail=""):
    if ok:
        print(f"ok    {what}")
    else:
        print(f"FAIL  {what} {detail}")
        FAILED.append(what)


def ask(port, raw, read_for=None, wait=10):
    """Sends raw bytes and reads the answer until the server closes, or for `read_for` seconds."""
    with socket.create_connection(("127.0.0.1", port), timeout=10) as s:
        s.sendall(raw)
        out = b""
        end = time.time() + (read_for if read_for else wait)
        s.settimeout(0.5)
        while time.time() < end:
            try:
                got = s.recv(65536)
            except socket.timeout:
                if read_for:
                    continue
                continue
            if not got:
                break
            out += got
        return out


def status(answer):
    line = answer.split(b"\r\n", 1)[0]
    parts = line.split(b" ")
    return int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else 0


def header(answer, name):
    head = answer.split(b"\r\n\r\n", 1)[0]
    for line in head.split(b"\r\n")[1:]:
        k, _, v = line.partition(b":")
        if k.strip().lower() == name.lower():
            return v.strip()
    return None


def body(answer):
    return answer.split(b"\r\n\r\n", 1)[1] if b"\r\n\r\n" in answer else b""


def get(path, extra=b""):
    return b"GET " + path + b" HTTP/1.1\r\nHost: test\r\n" + extra + b"\r\n"


def contribute(method, path, key=None, length=None, extra=b"", body=b""):
    h = method + b" /api/contribute/" + path + b" HTTP/1.1\r\nHost: test\r\nX-World: " + SERVER_CODE.encode() + b"\r\n"
    if key is not None:
        h += b"Authorization: Bearer " + key + b"\r\nX-Player: " + PLAYER + b"\r\n"
    if length is not None:
        h += b"Content-Length: " + str(length).encode() + b"\r\n"
    return h + extra + b"\r\n" + body


# The name the tests upload as, with the group code.
PLAYER = b"tester"


def setup(binary, data):
    """Makes the group code and gives it."""
    env = dict(os.environ, DATA_DIR=data)
    for words in (["group-code", "new"], ["servers", "add", SERVER_CODE, "test"], ["uploads", "on"]):
        subprocess.run([binary] + words, env=env, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    with open(os.path.join(data, "uploads", "keys", "group-code.txt"), "rb") as f:
        return f.read().strip()


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def start(binary, data, port, more_env=None):
    env = dict(os.environ, DATA_DIR=data, PORT=str(port))
    env.update(more_env or {})
    log = open(os.path.join(data, "server.log"), "wb")
    server = subprocess.Popen([binary], env=env, stdout=log, stderr=log)
    for _ in range(100):
        try:
            socket.create_connection(("127.0.0.1", port), timeout=1).close()
            return server
        except OSError:
            time.sleep(0.1)
    raise SystemExit("the server didn't start")


def run(binary, dump):
    data = tempfile.mkdtemp(prefix="jm-map-test-")
    try:
        key = setup(binary, data)
        port = free_port()
        server = start(binary, data, port)
        answers = []

        def keep(name, answer):
            answers.append((name, answer.replace(key, b"KEY")))
            return answer

        a = keep("page", ask(port, get(b"/")))
        check("GET / is the page", status(a) == 200 and b"<html" in body(a).lower(), a[:200])
        tag = header(a, b"etag")
        check("GET / has an ETag", tag is not None)
        a = keep("page again", ask(port, get(b"/", b"If-None-Match: W/" + (tag or b"x") + b"\r\n")))
        check("If-None-Match gives 304", status(a) == 304 and body(a) == b"", a[:200])
        a = keep("head", ask(port, b"HEAD / HTTP/1.1\r\nHost: test\r\n\r\n"))
        check("HEAD has a length and no body", status(a) == 200 and int(header(a, b"content-length") or 0) > 0 and body(a) == b"")
        for path in (b"/style.css", b"/pkg/viewer.js", b"/api/layers", b"/api/biomes"):
            a = keep(path.decode(), ask(port, get(path)))
            check(f"GET {path.decode()}", status(a) == 200 and len(body(a)) == int(header(a, b"content-length") or -1))
        # The page's own files go compressed to whoever takes it, the same once uncompressed.
        plain = body(ask(port, get(b"/pkg/viewer_bg.wasm")))
        a = ask(port, get(b"/pkg/viewer_bg.wasm", b"Accept-Encoding: gzip, deflate\r\n"))
        check("the viewer goes gzipped to who takes gzip", header(a, b"content-encoding") == b"gzip" and gzip.decompress(body(a)) == plain and len(body(a)) < len(plain) // 2, a[:300])
        check("... saying it varies with Accept-Encoding", header(a, b"vary") == b"Accept-Encoding")
        a = ask(port, get(b"/style.css", b"Accept-Encoding: gzip;q=0\r\n"))
        check("gzip;q=0 gets it plain", header(a, b"content-encoding") is None and status(a) == 200)
        a = ask(port, get(b"/api/layers", b"Accept-Encoding: gzip\r\n"))
        check("the API isn't compressed", header(a, b"content-encoding") is None and status(a) == 200)
        for path, code in ((b"/nope", 404), (b"/tiles/a/0,0.png", 404), (b"/tiles/../x/0,0.png", 400), (b"/thumbs/9/a/0,0.png", 404), (b"/biomes/a/0,0.json", 404)):
            a = keep(path.decode(), ask(port, get(path)))
            check(f"GET {path.decode()} is {code}", status(a) == code, a[:100])
        a = keep("post page", ask(port, b"POST / HTTP/1.1\r\nHost: test\r\nContent-Length: 0\r\n\r\n"))
        check("POST / is 405", status(a) == 405)
        a = keep("bad line", ask(port, b"GET /\r\n\r\n"))
        check("a bad request line is 400", status(a) == 400)
        a = keep("local players", ask(port, get(b"/api/local/players")))
        check("/api/local/players needs its secret", status(a) == 403)

        a = keep("events", ask(port, get(b"/api/events"), read_for=1.5))
        check("/api/events opens a stream", status(a) == 200 and header(a, b"content-type") == b"text/event-stream" and body(a).startswith(b"retry: 5000\n\n"), a[:300])
        check("/api/events stays open (no Connection: close)", header(a, b"connection") is None)

        a = keep("hello, no key", ask(port, contribute(b"GET", b"v1/hello")))
        check("hello without a key is 401", status(a) == 401)
        a = keep("hello", ask(port, contribute(b"GET", b"v1/hello", key)))
        check("hello with a key is 200", status(a) == 200 and b'"name":"tester"' in body(a), a[:300])
        a = keep("old protocol", ask(port, contribute(b"GET", b"v0/hello", key)))
        check("an old protocol is 426", status(a) == 426)
        a = keep("chunks, no length", ask(port, contribute(b"POST", b"v1/chunks", key, extra=b"Content-Encoding: gzip\r\n")))
        check("chunks without a length is 411", status(a) == 411)
        a = keep("chunks, too big", ask(port, contribute(b"POST", b"v1/chunks", key, length=3 * 1024 * 1024, extra=b"Content-Encoding: gzip\r\n")))
        check("chunks over 2 MiB is 413", status(a) == 413)
        big = gzip.compress(os.urandom(2 * 1024 * 1024 - 1024), compresslevel=0)[: 2 * 1024 * 1024]
        a = keep("chunks, 2 MiB", ask(port, contribute(b"POST", b"v1/chunks", key, length=len(big), extra=b"Content-Encoding: gzip\r\n", body=big)))
        check(f"a body of {len(big)} bytes is read whole and checked", status(a) in (400, 413) and b"incomplete" not in body(a), a[:300])
        place = b'{"dimension":"overworld","x":1.5,"y":64,"z":-3.25,"yaw":90}'
        a = keep("position", ask(port, contribute(b"POST", b"v1/position", key, length=len(place), body=place)))
        check("a position is taken or refused as bad, not lost", status(a) in (204, 400), a[:300])
        a = keep("position, late body", ask(port, contribute(b"POST", b"v1/position", key, length=len(place) + 10, body=place), wait=40))
        check("a body that doesn't come whole gets an answer in time", status(a) in (503, 400), a[:300])
        a = keep("delete position", ask(port, contribute(b"DELETE", b"v1/position", key)))
        check("DELETE position is 204", status(a) == 204 and header(a, b"content-length") is None)
        codes = [status(ask(port, contribute(b"GET", b"v1/hello", b"smg_" + b"x" * 43))) for _ in range(25)]
        check("wrong keys are slowed down", codes[0] == 401 and codes[-1] == 429, codes)

        server.terminate()
        server.wait(timeout=15)
        if dump:
            with open(dump, "wb") as f:
                for name, answer in answers:
                    f.write(b"=== " + name.encode() + b"\n" + answer + b"\n")
    finally:
        shutil.rmtree(data, ignore_errors=True)


def main():
    args = sys.argv[1:]
    dump = None
    if "--dump" in args:
        i = args.index("--dump")
        dump = args[i + 1]
        del args[i : i + 2]
    run(args[0], dump)
    print(f"{len(FAILED)} failed" if FAILED else "all passed")
    sys.exit(1 if FAILED else 0)


if __name__ == "__main__":
    main()
