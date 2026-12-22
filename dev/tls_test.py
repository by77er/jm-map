#!/usr/bin/env python3
"""Tests the HTTPS front end (front/) before the map server: HTTP/2 and HTTP/1.1, live streams, uploads, renewal, limits.

    dev/tls_test.py BINARY FRONT_BINARY [--stream-minutes N] [--quick]

It makes a certificate authority and a certificate for localhost in a temporary folder, and trusts them only there
(curl --cacert, Python's ssl with cafile): nothing goes into any system or browser store. Then it starts BINARY with
FRONT_PORT and a fresh DATA_DIR, and FRONT_BINARY on a free port in front of it, and asks it what dev/http_test.py asks over plain HTTP, over HTTP/2,
and then tries hostile clients. Memory is measured before and after the heavy parts.

Needs curl with HTTP/2, openssl, and for the frame-level attacks the Python packages h2, hpack and hyperframe (on
PYTHONPATH, such as the wheels in ~/.cache/h2-tools). The folder, its keys and the group code are deleted at the end.
"""

import os
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import http_test as base  # noqa: E402

check = base.check


def rss_kb(pid):
    with open(f"/proc/{pid}/status") as f:
        for line in f:
            if line.startswith("VmRSS:"):
                return int(line.split()[1])
    return 0


def fds(pid):
    return len(os.listdir(f"/proc/{pid}/fd"))


def make_certs(folder, name="cert", dns="localhost"):
    """A test authority, and a certificate for localhost (or DNS) and 127.0.0.1 that it signed."""
    ca_key, ca = os.path.join(folder, "ca.key"), os.path.join(folder, "ca.pem")
    if not os.path.exists(ca):
        subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",
                        "-keyout", ca_key, "-out", ca, "-days", "2", "-subj", "/CN=jm-map test authority",
                        "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "keyUsage=critical,keyCertSign,cRLSign"],
                       check=True, capture_output=True)
    key, csr, cert = (os.path.join(folder, f"{name}.{e}") for e in ("key", "csr", "pem"))
    ext = os.path.join(folder, "ext.cnf")
    with open(ext, "w") as f:
        f.write(f"subjectAltName=DNS:{dns},IP:127.0.0.1\nextendedKeyUsage=serverAuth\nkeyUsage=critical,digitalSignature\n"
                "basicConstraints=CA:FALSE\nsubjectKeyIdentifier=hash\nauthorityKeyIdentifier=keyid,issuer\n")
    subprocess.run(["openssl", "req", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-keyout", key,
                    "-out", csr, "-subj", f"/CN={dns}"], check=True, capture_output=True)
    subprocess.run(["openssl", "x509", "-req", "-in", csr, "-CA", ca, "-CAkey", ca_key, "-CAcreateserial", "-out", cert,
                    "-days", "1", "-extfile", ext], check=True, capture_output=True)
    return ca, cert, key


class Curl:
    def __init__(self, port, ca, folder):
        self.port, self.ca, self.folder = port, ca, folder

    def __call__(self, path, method="GET", headers=(), body=None, version="--http2", timeout=30, raw=False):
        """Gives (status, http version, headers as a dict of lists, body)."""
        out, head = os.path.join(self.folder, "out"), os.path.join(self.folder, "head")
        args = ["curl", "-sS", version, "--cacert", self.ca, "-o", out, "-D", head, "-w", "%{http_code} %{http_version}",
                "--max-time", str(timeout), "--path-as-is", "-X", method, "-H", "Expect:"]
        if method == "HEAD":
            args[args.index("-X"):args.index("-X") + 2] = ["-I"]
        for h in headers:
            args += ["-H", h]
        if body is not None:
            bodyfile = os.path.join(self.folder, "body")
            with open(bodyfile, "wb") as f:
                f.write(body)
            args += ["--data-binary", "@" + bodyfile]
        args.append(f"https://localhost:{self.port}{path}")
        done = subprocess.run(args, capture_output=True)
        code, _, ver = done.stdout.decode().partition(" ")
        hdrs = {}
        if os.path.exists(head):
            with open(head, "rb") as f:
                for line in f.read().split(b"\r\n")[1:]:
                    k, _, v = line.partition(b":")
                    if k:
                        hdrs.setdefault(k.strip().lower().decode(), []).append(v.strip().decode())
        data = open(out, "rb").read() if os.path.exists(out) else b""
        for f in (out, head):
            if os.path.exists(f):
                os.remove(f)
        return int(code) if code.isdigit() else 0, ver, hdrs, data


def tls_socket(port, ca, alpn=("h2",)):
    ctx = ssl.create_default_context(cafile=ca)
    ctx.set_alpn_protocols(list(alpn))
    s = socket.create_connection(("127.0.0.1", port), timeout=10)
    return ctx.wrap_socket(s, server_hostname="localhost")


def is_closed(s, wait):
    """Whether the server closes this connection within `wait` seconds."""
    s.settimeout(wait)
    try:
        while True:
            if not s.recv(65536):
                return True
    except (socket.timeout, TimeoutError):
        return False
    except (OSError, ssl.SSLError):
        return True


def contribute_headers(key=None, extra=()):
    h = ["X-World: " + base.SERVER_CODE]
    if key:
        h.append("Authorization: Bearer " + key)
        h.append("X-Player: tester")
    return h + list(extra)


def basic(curl, key, version):
    v = "HTTP/2" if version == "--http2" else "HTTP/1.1"
    want = "2" if version == "--http2" else "1.1"
    code, ver, h, b = curl("/", version=version)
    check(f"{v}: GET / is the page", code == 200 and ver == want and b"<html" in b.lower(), (code, ver))
    tag = (h.get("etag") or ["x"])[0]
    check(f"{v}: no Connection header", "connection" not in h or version != "--http2")
    code, _, _, b = curl("/", headers=["If-None-Match: " + tag], version=version)
    check(f"{v}: If-None-Match gives 304", code == 304 and b == b"", code)
    code, _, h, b = curl("/", method="HEAD", version=version)
    # curl -I writes the head where the body would go, and reads no body.
    check(f"{v}: HEAD has a length", code == 200 and int((h.get("content-length") or ["0"])[0]) > 0, (code, h))
    for path in ("/style.css", "/pkg/viewer.js", "/pkg/viewer_bg.wasm", "/api/layers", "/api/biomes"):
        code, _, h, b = curl(path, version=version)
        check(f"{v}: GET {path}", code == 200 and len(b) == int((h.get("content-length") or ["-1"])[0]), code)
    for path, want_code in (("/nope", 404), ("/tiles/a/0,0.png", 404), ("/tiles/%2e%2e/x/0,0.png", 400), ("/api/local/players", 404)):
        code, *_ = curl(path, version=version)
        check(f"{v}: GET {path} is {want_code}", code == want_code, code)
    code, *_ = curl("/", method="POST", body=b"", version=version)
    check(f"{v}: POST / is 405", code == 405, code)
    code, _, _, b = curl("/api/contribute/v1/hello", headers=contribute_headers(), version=version)
    check(f"{v}: hello without a key is 401", code == 401, code)
    code, _, _, b = curl("/api/contribute/v1/hello", headers=contribute_headers(key), version=version)
    check(f"{v}: hello with a key is 200", code == 200 and b'"name":"tester"' in b, (code, b[:100]))
    big = __import__("gzip").compress(os.urandom(2 * 1024 * 1024 - 1024), compresslevel=0)[: 2 * 1024 * 1024]
    code, _, _, b = curl("/api/contribute/v1/chunks", method="POST", body=big, version=version,
                         headers=contribute_headers(key, ["Content-Encoding: gzip", "Content-Type: application/octet-stream"]))
    check(f"{v}: an upload of {len(big)} bytes is read whole and checked", code == 400 and b"bad_body" in b, (code, b[:200]))
    # HTTP/2 resets a stream whose body isn't as long as it says (RFC 9113, 8.1.1), so there it is all sent.
    if version == "--http2":
        code, *_ = curl("/api/contribute/v1/chunks", method="POST", body=b"x" * 3145728, version=version,
                        headers=contribute_headers(key, ["Content-Encoding: gzip"]))
    else:
        code, *_ = curl("/api/contribute/v1/chunks", method="POST", body=b"x" * 100, version=version,
                        headers=contribute_headers(key, ["Content-Encoding: gzip", "Content-Length: 3145728"]))
    check(f"{v}: an upload that says it is over 2 MiB is 413", code == 413, code)
    place = b'{"dimension":"overworld","x":1.5,"y":64,"z":-3.25,"yaw":90}'
    code, _, _, b = curl("/api/contribute/v1/position", method="POST", body=place, version=version,
                         headers=contribute_headers(key, ["Content-Type: application/json"]))
    check(f"{v}: a position is taken or refused as bad", code in (204, 400), (code, b[:200]))


def stream(port, ca, seconds, alpn):
    """Follows /api/events for `seconds`, and gives what came, and whether it was still open at the end."""
    s = tls_socket(port, ca, alpn=(alpn,))
    if alpn == "h2":
        import h2.connection
        import h2.events
        conn = h2.connection.H2Connection()
        conn.initiate_connection()
        conn.send_headers(1, [(":method", "GET"), (":path", "/api/events"), (":scheme", "https"), (":authority", "localhost")], end_stream=True)
        s.sendall(conn.data_to_send())
    else:
        s.sendall(b"GET /api/events HTTP/1.1\r\nHost: localhost\r\n\r\n")
    got = b""
    end = time.time() + seconds
    open_ = True
    s.settimeout(1)
    while time.time() < end:
        try:
            data = s.recv(65536)
        except (socket.timeout, TimeoutError):
            continue
        if not data:
            open_ = False
            break
        if alpn == "h2":
            for e in conn.receive_data(data):
                if isinstance(e, h2.events.DataReceived):
                    got += e.data
                    conn.acknowledge_received_data(len(e.data), e.stream_id)
                elif isinstance(e, (h2.events.StreamEnded, h2.events.StreamReset, h2.events.ConnectionTerminated)):
                    open_ = False
            s.sendall(conn.data_to_send())
            if not open_:
                break
        else:
            got += data
    s.close()
    return got, open_


def hostile(port, ca, data, server, key, curl):
    # Handshakes that never come: the server closes them.
    s = socket.create_connection(("127.0.0.1", port))
    check("a client that never starts its handshake is closed within 12 s", is_closed(s, 13))
    s.close()
    # Too many connections from one address.
    held = []
    for _ in range(60):
        try:
            held.append(tls_socket(port, ca))
        except (OSError, ssl.SSLError):
            break
    check("one address gets at most 48 connections", len(held) <= 48, len(held))
    for s in held:
        s.close()
    time.sleep(0.5)
    code, *_ = curl("/")
    check("and gets in again once they close", code == 200, code)
    # Rapid reset: open and cancel streams at once.
    import h2.connection
    import h2.errors
    import h2.events
    import h2.exceptions
    s = tls_socket(port, ca)
    conn = h2.connection.H2Connection()
    conn.initiate_connection()
    # rattle-h2 lets some thousands of streams end early (about 7000 here, all at once) before it ends the
    # connection; this is well past that.
    sid = 1
    try:
        for i in range(10000):
            conn.send_headers(sid, [(":method", "GET"), (":path", "/api/layers"), (":scheme", "https"), (":authority", "localhost")], end_stream=True)
            conn.reset_stream(sid, h2.errors.ErrorCodes.CANCEL)
            sid += 2
            if i % 100 == 99:
                s.sendall(conn.data_to_send())
        s.sendall(conn.data_to_send())
    except OSError:
        pass
    check("a client that resets thousands of streams at once loses its connection", is_closed(s, 10))
    s.close()
    # A header block that is too large.
    s = tls_socket(port, ca)
    conn = h2.connection.H2Connection()
    conn.initiate_connection()
    conn.send_headers(1, [(":method", "GET"), (":path", "/"), (":scheme", "https"), (":authority", "localhost")] +
                      [(f"x-{i}", "y" * 4000) for i in range(40)], end_stream=True)
    try:
        s.sendall(conn.data_to_send())
    except OSError:
        pass
    # The server may refuse the one request (a reset, or 431) or end the connection; it must not answer it.
    refused, answered = False, None
    s.settimeout(10)
    try:
        while not refused and answered is None:
            d = s.recv(65536)
            if not d:
                refused = True
                break
            for e in conn.receive_data(d):
                if isinstance(e, (h2.events.StreamReset, h2.events.ConnectionTerminated)):
                    refused = True
                elif isinstance(e, h2.events.ResponseReceived):
                    answered = dict(e.headers).get(b":status")
            s.sendall(conn.data_to_send())
    except (OSError, ssl.SSLError, h2.exceptions.ProtocolError):
        refused = True
    check("a header block over 64 KiB is refused", refused or answered == b"431", answered)
    s.close()
    # A body that comes slowly: the upload gets its answer once BODY_TIME has passed, and no worker waits for it.
    s = tls_socket(port, ca, alpn=("http/1.1",))
    s.sendall(("POST /api/contribute/v1/chunks HTTP/1.1\r\nHost: localhost\r\nX-World: " + base.SERVER_CODE +
               "\r\nAuthorization: Bearer " + key + "\r\nX-Player: tester\r\nContent-Encoding: gzip\r\nContent-Length: 1000\r\n\r\nxx").encode())
    t0 = time.time()
    code, *_ = curl("/api/layers")
    check("while an upload drips in, the map still answers", code == 200, code)
    s.settimeout(40)
    answer = b""
    try:
        while True:
            d = s.recv(65536)
            if not d:
                break
            answer += d
    except (OSError, ssl.SSLError):
        pass
    check("a body that doesn't come is answered after about 30 s", answer[:12] in (b"HTTP/1.1 503", b"HTTP/1.1 400") and 25 < time.time() - t0 < 40, (answer[:60], time.time() - t0))
    s.close()
    # Too many requests from one address, with no key at all.
    codes = [curl("/api/contribute/v1/hello", headers=contribute_headers())[0] for _ in range(70)]
    check("one address is slowed down after 60 quick requests", codes[0] in (401, 429) and codes[-1] == 429 and 429 in codes, codes[-5:])


def open_stream(port, ca, alpn):
    """A live stream, opened and read past its first event."""
    s = tls_socket(port, ca, alpn=(alpn,))
    conn = None
    if alpn == "h2":
        import h2.connection
        conn = h2.connection.H2Connection()
        conn.initiate_connection()
        conn.send_headers(1, [(":method", "GET"), (":path", "/api/events"), (":scheme", "https"), (":authority", "localhost")], end_stream=True)
        s.sendall(conn.data_to_send())
    else:
        s.sendall(b"GET /api/events HTTP/1.1\r\nHost: localhost\r\n\r\n")
    s.settimeout(5)
    s.recv(65536)
    return s, conn


def ends_within(s, conn, seconds):
    """Whether the stream ends (or its connection does) within `seconds`."""
    import h2.events
    end = time.time() + seconds
    while time.time() < end:
        s.settimeout(max(0.1, end - time.time()))
        try:
            d = s.recv(65536)
        except (socket.timeout, TimeoutError):
            return False
        except (OSError, ssl.SSLError):
            return True
        if not d:
            return True
        if conn is not None:
            for e in conn.receive_data(d):
                if isinstance(e, (h2.events.StreamEnded, h2.events.StreamReset, h2.events.ConnectionTerminated)):
                    return True
            try:
                s.sendall(conn.data_to_send())
            except OSError:
                return True
    return False


def shutdown(port, ca, front, key):
    """SIGTERM with work in flight: streams end, a request already begun is answered, and it exits."""
    streams = [open_stream(port, ca, "h2"), open_stream(port, ca, "http/1.1")]
    place = b'{"dimension":"overworld","x":1.5,"y":64,"z":-3.25,"yaw":90}'
    up = tls_socket(port, ca, alpn=("http/1.1",))
    up.sendall(("POST /api/contribute/v1/position HTTP/1.1\r\nHost: localhost\r\nX-World: " + base.SERVER_CODE +
                "\r\nAuthorization: Bearer " + key + "\r\nX-Player: tester\r\nContent-Type: application/json\r\nContent-Length: " +
                str(len(place)) + "\r\n\r\n").encode() + place[:10])
    time.sleep(0.5)
    t0 = time.time()
    front.send_signal(__import__("signal").SIGTERM)
    check("on SIGTERM, an HTTP/2 live stream ends within 3 s", ends_within(*streams[0], 3))
    check("on SIGTERM, an HTTP/1.1 live stream ends within 3 s", ends_within(*streams[1], 3))
    try:
        s = socket.create_connection(("127.0.0.1", port), timeout=2)
        refused = is_closed(s, 3)
        s.close()
    except OSError:
        refused = True
    check("once stopping, a new connection is closed", refused)
    up.sendall(place[10:])
    up.settimeout(10)
    answer = b""
    try:
        while True:
            d = up.recv(65536)
            if not d:
                break
            answer += d
    except (OSError, ssl.SSLError):
        pass
    check("an upload begun before the stop is still answered", answer[:12] in (b"HTTP/1.1 204", b"HTTP/1.1 400"), answer[:60])
    try:
        code = front.wait(timeout=15)
    except subprocess.TimeoutExpired:
        code = None
    check("the front end exits by itself once they are done", code is not None and time.time() - t0 < 15, (code, time.time() - t0))
    for s, _ in streams:
        s.close()
    up.close()


def run(binary, front_binary, minutes, quick):
    folder = tempfile.mkdtemp(prefix="jm-map-tls-test-")
    try:
        ca, cert, keyfile = make_certs(folder)
        _, tiles_cert, tiles_key = make_certs(folder, "tiles", "tiles.test")
        data = os.path.join(folder, "data")
        os.mkdir(data)
        key = base.setup(binary, data).decode()
        port, plain, inner = base.free_port(), base.free_port(), base.free_port()
        server = base.start(binary, data, plain, {"FRONT_PORT": str(inner)})
        front_log = open(os.path.join(folder, "front.log"), "wb")
        front = subprocess.Popen([front_binary], stdout=front_log, stderr=front_log, env=dict(
            os.environ, FRONT_LISTEN=f"127.0.0.1:{port}", FRONT_CERT=cert, FRONT_KEY=keyfile, FRONT_BACKEND=f"127.0.0.1:{inner}",
            FRONT_TILES_NAME="tiles.test", FRONT_CERT_TILES=tiles_cert, FRONT_KEY_TILES=tiles_key))
        for _ in range(100):
            try:
                socket.create_connection(("127.0.0.1", port), timeout=1).close()
                break
            except OSError:
                time.sleep(0.1)
        curl = Curl(port, ca, folder)
        print(f"server {server.pid}, plain on {plain}, its front port {inner}; front end {front.pid}, TLS on {port}")
        rss = lambda: (rss_kb(server.pid), rss_kb(front.pid))
        rss0 = rss()

        basic(curl, key, "--http2")
        basic(curl, key, "--http1.1")
        a = base.ask(plain, base.get(b"/api/layers"))
        check("plain HTTP still works beside TLS", base.status(a) == 200)
        a = base.ask(plain, base.get(b"/api/local/players"))
        check("/api/local/players on the plain port is as before (403 without its token)", base.status(a) == 403, a[:100])

        # The tiles host's own certificate, chosen by SNI; any other name, and none, gets the main one.
        def served(*sni):
            out = subprocess.run(["openssl", "s_client", "-connect", f"127.0.0.1:{port}", *sni], input=b"", capture_output=True).stdout
            return subprocess.run(["openssl", "x509", "-noout", "-subject"], input=out, capture_output=True).stdout.decode()
        check("SNI tiles.test gets the tiles certificate", "tiles.test" in served("-servername", "tiles.test"), served("-servername", "tiles.test"))
        check("SNI TILES.TEST too", "tiles.test" in served("-servername", "TILES.TEST"))
        check("SNI localhost gets the main one", "localhost" in served("-servername", "localhost"))
        check("another name gets the main one", "localhost" in served("-servername", "map.test"))
        check("no SNI gets the main one", "localhost" in served("-noservername"))
        for env, why in (({"FRONT_TILES_NAME": "tiles.test"}, "only some of the tiles settings"),
                         ({"FRONT_TILES_NAME": "other.test", "FRONT_CERT_TILES": tiles_cert, "FRONT_KEY_TILES": tiles_key}, "a tiles certificate for another name"),
                         ({"FRONT_TILES_NAME": "tiles.test", "FRONT_CERT_TILES": tiles_cert, "FRONT_KEY_TILES": keyfile}, "a tiles key that doesn't fit")):
            done = subprocess.run([front_binary], capture_output=True, timeout=15, env=dict(
                os.environ, FRONT_LISTEN=f"127.0.0.1:{base.free_port()}", FRONT_CERT=cert, FRONT_KEY=keyfile, FRONT_BACKEND=f"127.0.0.1:{inner}", **env))
            check(f"the front end refuses to start with {why}", done.returncode != 0 and b"PRIVATE KEY" not in done.stderr, done.stderr[-200:])

        got, open_ = stream(port, ca, 3, "h2")
        check("HTTP/2: /api/events opens a stream", got.startswith(b"retry: 5000\n\n") and open_, got[:80])
        got, open_ = stream(port, ca, 3, "http/1.1")
        check("HTTP/1.1 over TLS: /api/events opens a stream", b"text/event-stream" in got and b"retry: 5000" in got and open_, got[:200])

        # Many requests at once, and many connections one after the other.
        rss1 = rss()
        done = subprocess.run(["curl", "-sS", "--http2", "--cacert", ca, "-o", "/dev/null", "-w", "\n=code %{http_code}=\n",
                               "--parallel", "--parallel-max", "50"] +
                              [f"https://localhost:{port}/api/layers"] * 500, capture_output=True)
        # Only the first answer goes to -o; the others' bodies come out between the codes.
        codes = __import__("re").findall(r"=code (\d+)=", done.stdout.decode())
        check("500 requests on one HTTP/2 connection, 50 at once", codes.count("200") == 500, (len(codes), set(codes)))
        for _ in range(3):
            for _ in range(100):
                s = tls_socket(port, ca)
                s.close()
        time.sleep(1)
        rss2 = rss()
        for _ in range(3):
            subprocess.run(["curl", "-sS", "--http2", "--cacert", ca, "-o", "/dev/null", "--parallel", "--parallel-max", "50"] +
                           [f"https://localhost:{port}/style.css"] * 500, capture_output=True)
            for _ in range(100):
                s = tls_socket(port, ca)
                s.close()
        time.sleep(1)
        rss3 = rss()
        print(f"memory: {rss0} kB at start, {rss1} after the basics, {rss2} after 500 requests and 300 handshakes, "
              f"{rss3} after three times as many again")
        check("memory stays flat (under 8 MB more after the second round than after the first, each program)",
              all(b - a < 8 * 1024 for a, b in zip(rss2, rss3)), (rss2, rss3))

        # A renewed certificate is taken without a restart.
        old = subprocess.run(["openssl", "s_client", "-connect", f"127.0.0.1:{port}", "-servername", "localhost"],
                             input=b"", capture_output=True).stdout
        _, new_cert, new_key = make_certs(folder, "renewed")
        shutil.copy(new_key, keyfile)
        shutil.copy(new_cert, cert)
        if not quick:
            time.sleep(65)
            after = subprocess.run(["openssl", "s_client", "-connect", f"127.0.0.1:{port}", "-servername", "localhost"],
                                   input=b"", capture_output=True).stdout
            serial = lambda out: subprocess.run(["openssl", "x509", "-noout", "-serial"], input=out, capture_output=True).stdout
            check("a renewed certificate is served within a minute, without a restart", serial(old) != serial(after) and serial(after) != b"", (serial(old), serial(after)))
            code, *_ = curl("/")
            check("and it works", code == 200, code)

        if not quick:
            hostile(port, ca, data, server, key, curl)

        if minutes > 0:
            got, open_ = stream(port, ca, minutes * 60, "h2")
            beats = got.count(b": still here")
            check(f"an HTTP/2 live stream stays open for {minutes} minutes, with a keep-alive every 20 s",
                  open_ and beats >= minutes * 3 - 1, (open_, beats))

        rss4 = rss()
        print(f"memory at the end: {rss4} kB; open files: {fds(server.pid)} map, {fds(front.pid)} front end")
        check("the front end is still running", front.poll() is None)
        shutdown(port, ca, front, key)
        for p in (front, server):
            if p.poll() is None:
                p.terminate()
                p.wait(timeout=15)
        log = open(os.path.join(data, "server.log"), "rb").read() + open(os.path.join(folder, "front.log"), "rb").read()
        check("the logs have no key in them", key.encode() not in log and b"PRIVATE KEY" not in log)
        check("the front end says it stopped", b"jm-map-front: stopped" in log)
    finally:
        shutil.rmtree(folder, ignore_errors=True)


def main():
    args = sys.argv[1:]
    minutes, quick = 0, False
    if "--stream-minutes" in args:
        i = args.index("--stream-minutes")
        minutes = float(args[i + 1])
        del args[i : i + 2]
    if "--quick" in args:
        args.remove("--quick")
        quick = True
    run(args[0], args[1], minutes, quick)
    print(f"{len(base.FAILED)} failed: {base.FAILED}" if base.FAILED else "all passed")
    sys.exit(1 if base.FAILED else 0)


if __name__ == "__main__":
    main()
