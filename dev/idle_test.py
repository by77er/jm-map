#!/usr/bin/env python3
"""Checks that the front end rests when its connections do: idle HTTP/1.1 and HTTP/2 connections, and a stream of
events left open over each, may cost almost no CPU.

    dev/idle_test.py BINARY FRONT_BINARY

Needs h2 on PYTHONPATH, as dev/grpc_test.py does, and Linux's /proc. Everything is deleted at the end.
"""

import os
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import h2.config  # noqa: E402
import h2.connection  # noqa: E402
import http_test as base  # noqa: E402
import tls_test  # noqa: E402
from http_test import check  # noqa: E402

# The most of one core the front end may use while everything is idle.
MOST = 0.05


def ticks(pid):
    fields = open(f"/proc/{pid}/stat").read().rsplit(")", 1)[1].split()
    return int(fields[11]) + int(fields[12])


def used(pid, seconds=3):
    before = ticks(pid)
    time.sleep(seconds)
    return (ticks(pid) - before) / os.sysconf("SC_CLK_TCK") / seconds


def run(binary, front_binary):
    folder = tempfile.mkdtemp(prefix="jm-map-idle-test-")
    server = front = None
    held = []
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

        def tls(alpn):
            context = ssl.create_default_context(cafile=ca)
            context.set_alpn_protocols([alpn])
            s = context.wrap_socket(socket.create_connection(("127.0.0.1", port), timeout=10), server_hostname="localhost")
            held.append(s)
            return s

        def over_h2(path):
            s = tls("h2")
            c = h2.connection.H2Connection(h2.config.H2Configuration(client_side=True))
            c.initiate_connection()
            c.send_headers(1, [(":method", "GET"), (":scheme", "https"), (":path", path), (":authority", "localhost")],
                           end_stream=True)
            s.sendall(c.data_to_send())
            time.sleep(0.5)
            s.recv(65536)

        n = used(front.pid)
        check("no connections: the front end rests", n < MOST, f"{n:.0%}")
        s = tls("http/1.1")
        s.sendall(b"GET /api/layers HTTP/1.1\r\nHost: localhost\r\n\r\n")
        time.sleep(0.5)
        s.recv(65536)
        n = used(front.pid)
        check("an idle HTTP/1.1 connection costs nothing", n < MOST, f"{n:.0%}")
        s = tls("http/1.1")
        s.sendall(b"GET /api/events HTTP/1.1\r\nHost: localhost\r\n\r\n")
        time.sleep(0.5)
        s.recv(65536)
        n = used(front.pid)
        check("an open stream of events over HTTP/1.1 costs nothing", n < MOST, f"{n:.0%}")
        over_h2("/api/layers")
        n = used(front.pid)
        check("an idle HTTP/2 connection costs nothing", n < MOST, f"{n:.0%}")
        over_h2("/api/events")
        n = used(front.pid)
        check("an open stream of events over HTTP/2 costs nothing", n < MOST, f"{n:.0%}")
        check("the front end is still up", front.poll() is None)
    finally:
        for s in held:
            s.close()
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
