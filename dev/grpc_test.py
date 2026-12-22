#!/usr/bin/env python3
"""Tests gRPC for the mod's uploads (proto/shared_map.proto), through the front end, as the mod would use it.

    dev/grpc_test.py BINARY FRONT_BINARY

It starts both as dev/tls_test.py does, with a test certificate trusted only here, and makes gRPC calls over HTTP/2 with
the Python package h2 (on PYTHONPATH, such as the wheels in ~/.cache/h2-tools). The messages are written and read by a few
lines here, from the .proto's field numbers, so the test needs no Protocol Buffers library. Everything is deleted at the
end.
"""

import gzip
import hashlib
import os
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import http_test as base  # noqa: E402
import tls_test  # noqa: E402
from http_test import check  # noqa: E402

import h2.config  # noqa: E402
import h2.connection  # noqa: E402
import h2.events  # noqa: E402

SERVICE = "/sharedmap.v1.Contribute/"


# Protocol Buffers, as much as this needs.

def varint(n):
    out = bytearray()
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def zigzag(n):
    return (n << 1) ^ (n >> 63)


def f_int(number, n):
    return varint(number << 3) + varint(n & 0xFFFFFFFFFFFFFFFF) if n else b""


def f_sint(number, n):
    return f_int(number, zigzag(n))


def f_bytes(number, data):
    data = data.encode() if isinstance(data, str) else data
    return varint(number << 3 | 2) + varint(len(data)) + data


def f_fixed64(number, n):
    return varint(number << 3 | 1) + struct.pack("<Q", n)


def parse(data):
    """{field number: [values]}, ints for varints and fixed64, bytes for the rest."""
    out, i = {}, 0
    while i < len(data):
        key, i = read_varint(data, i)
        number, wire = key >> 3, key & 7
        if wire == 0:
            value, i = read_varint(data, i)
        elif wire == 1:
            value, i = struct.unpack_from("<Q", data, i)[0], i + 8
        elif wire == 2:
            n, i = read_varint(data, i)
            value, i = data[i:i + n], i + n
        elif wire == 5:
            value, i = struct.unpack_from("<I", data, i)[0], i + 4
        else:
            raise ValueError("wire type %d" % wire)
        out.setdefault(number, []).append(value)
    return out


def read_varint(data, i):
    n = shift = 0
    while True:
        b = data[i]
        i += 1
        n |= (b & 0x7F) << shift
        shift += 7
        if not b & 0x80:
            return n, i


def one(fields, number, default=None):
    return fields.get(number, [default])[0]


def upload(seq, number, inner):
    return f_int(1, seq) + f_bytes(number, inner)


def position(x, y, z, yaw, dimension="minecraft:overworld"):
    return f_bytes(1, dimension) + f_sint(2, x) + f_sint(3, y) + f_sint(4, z) + f_int(5, yaw)


# Land, as the mod sends it.

def s(text):
    b = text.encode()
    return struct.pack(">H", len(b)) + b


def layer():
    columns = struct.pack(">HhhBBBB", 0, 64, 64, 0, 0, 0, 0) * 256
    return struct.pack(">Bb", 0, 0) + b"\xff" * 32 + struct.pack(">H", 1) + s("minecraft:stone") + bytes([1]) + \
        s("minecraft:plains") + columns


def land(x, z):
    one_layer = layer()
    raw = b"SMC1" + s("minecraft:overworld") + struct.pack(">H", 1) + struct.pack(">iiqB", x, z, 1766000000000, 1) + one_layer
    return raw, int(hashlib.sha256(one_layer).hexdigest()[:16], 16)


# gRPC over HTTP/2.

class Connection:
    def __init__(self, port, ca):
        self.sock = tls_test.tls_socket(port, ca)
        self.conn = h2.connection.H2Connection(config=h2.config.H2Configuration(client_side=True))
        self.conn.initiate_connection()
        self.flush()
        self.calls = {}

    def flush(self):
        self.sock.sendall(self.conn.data_to_send())

    def open(self, method, key=None, world=base.SERVER_CODE, extra=()):
        stream = self.conn.get_next_available_stream_id()
        headers = [(":method", "POST"), (":scheme", "https"), (":path", SERVICE + method), (":authority", "localhost"),
                   ("content-type", "application/grpc"), ("te", "trailers"), ("user-agent", "sharedmap/test")]
        if key:
            headers.append(("authorization", "Bearer " + key))
            if not any(k == "x-player" for k, _ in extra):
                headers.append(("x-player", "tester"))
        if world:
            headers.append(("x-world", world))
        self.conn.send_headers(stream, headers + list(extra))
        self.flush()
        self.calls[stream] = {"headers": None, "data": b"", "trailers": None, "ended": False}
        return stream

    def send(self, stream, message, end=False, compressed=False):
        self.conn.send_data(stream, bytes([1 if compressed else 0]) + struct.pack(">I", len(message)) + message, end_stream=end)
        self.flush()

    def end(self, stream):
        self.conn.end_stream(stream)
        self.flush()

    def pump(self, seconds):
        """Reads what comes for up to `seconds`, or until the connection closes."""
        self.sock.settimeout(0.2)
        until = time.time() + seconds
        while time.time() < until:
            try:
                data = self.sock.recv(65536)
            except (socket.timeout, TimeoutError):
                continue
            if not data:
                return
            for event in self.conn.receive_data(data):
                call = self.calls.get(getattr(event, "stream_id", None))
                if isinstance(event, h2.events.ResponseReceived) and call is not None:
                    call["headers"] = dict(event.headers)
                elif isinstance(event, h2.events.DataReceived) and call is not None:
                    call["data"] += event.data
                    self.conn.acknowledge_received_data(event.flow_controlled_length, event.stream_id)
                elif isinstance(event, h2.events.TrailersReceived) and call is not None:
                    call["trailers"] = dict(event.headers)
                elif isinstance(event, h2.events.StreamEnded) and call is not None:
                    call["ended"] = True
                elif isinstance(event, h2.events.StreamReset) and call is not None:
                    call["ended"] = True
            self.flush()

    def wait(self, stream, seconds=10, messages=None):
        """Waits for the call's end, or for that many messages."""
        until = time.time() + seconds
        while time.time() < until:
            call = self.calls[stream]
            if call["ended"] or (messages is not None and len(self.messages(stream)) >= messages):
                return
            self.pump(0.3)

    def messages(self, stream):
        data, out = self.calls[stream]["data"], []
        while len(data) >= 5:
            n = struct.unpack(">I", data[1:5])[0]
            if len(data) < 5 + n:
                break
            out.append(data[5:5 + n])
            data = data[5 + n:]
        return out

    def status(self, stream):
        """grpc-status, from the trailers or a trailers-only answer, and the metadata it came with."""
        call = self.calls[stream]
        fields = call["trailers"] or call["headers"] or {}
        fields = {k.decode() if isinstance(k, bytes) else k: v.decode() if isinstance(v, bytes) else v for k, v in fields.items()}
        code = fields.get("grpc-status")
        return (int(code) if code is not None else None), fields

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


def unary(port, ca, method, message, key, world=base.SERVER_CODE):
    c = Connection(port, ca)
    try:
        stream = c.open(method, key, world)
        c.send(stream, message, end=True)
        c.wait(stream)
        replies = c.messages(stream)
        code, fields = c.status(stream)
        return code, fields, (parse(replies[0]) if replies else None)
    finally:
        c.close()


def players(binary, data, port):
    done = subprocess.run([binary, "players", "list"], capture_output=True, text=True, env=dict(os.environ, DATA_DIR=data, PORT=str(port)))
    return done.stdout + done.stderr


def run(binary, front_binary):
    folder = tempfile.mkdtemp(prefix="jm-map-grpc-test-")
    server = front = None
    try:
        ca, cert, keyfile = tls_test.make_certs(folder)
        data = os.path.join(folder, "data")
        os.mkdir(data)
        key = base.setup(binary, data).decode()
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
        curl = tls_test.Curl(port, ca, folder)

        # Hello and SignIn
        code, fields, reply = unary(port, ca, "Hello", f_int(1, 2), key)
        check("Hello answers", code == 0 and reply is not None, (code, fields))
        reply = reply or {}
        check("Hello: protocol 2", one(reply, 1) == 2, reply)
        check("Hello: who it is", one(reply, 3) == b"tester", reply.get(3))
        servers = [parse(s) for s in reply.get(4, [])]
        check("Hello: the server on the list", any(one(s, 1) == base.SERVER_CODE.encode() for s in servers), servers)
        features = reply.get(5, [])
        check("Hello: the features, gRPC among them", b"position" in features and b"have" in features and b"grpc" in features, features)
        check("Hello: the limits", one(reply, 6, 0) > 0 and one(reply, 7, 0) > 0 and one(reply, 8) == 4, reply)
        code, fields, _ = unary(port, ca, "Hello", f_int(1, 2), "not-a-key")
        check("Hello with a wrong key is UNAUTHENTICATED, bad_key", code == 16 and fields.get("sharedmap-error") == "bad_key", (code, fields))
        code, fields, _ = unary(port, ca, "Hello", f_int(1, 2), None)
        check("Hello without a key is UNAUTHENTICATED", code == 16, (code, fields))
        code, _, _, b = curl("/api/contribute/v1/hello", headers=tls_test.contribute_headers(key))
        check("the JSON hello through the front end lists grpc", code == 200 and b'"grpc"' in b, (code, b[:200]))
        a = base.ask(plain, base.contribute(b"GET", b"v1/hello", key.encode()))
        check("the JSON hello on the plain port doesn't", base.status(a) == 200 and b'"grpc"' not in base.body(a), a[:300])
        code, fields, reply = unary(port, ca, "SignIn", b"", key)
        check("SignIn gives a link", code == 0 and reply is not None and one(reply, 1, b"").startswith(b"/sign-in#")
              and len(one(reply, 1, b"")) == 9 + 43 and one(reply, 2) == 300, (code, fields, reply))
        code, fields, _ = unary(port, ca, "Nope", b"", key)
        check("a method that isn't there is UNIMPLEMENTED", code == 12, (code, fields))

        # Share
        c = Connection(port, ca)
        stream = c.open("Share", key)
        c.send(stream, upload(0, 3, position(10, 64, -20, 90)))
        c.pump(1.5)
        listed = players(binary, data, plain)
        check("a position shows the marker", "tester" in listed and "10" in listed and "-20" in listed, listed)
        raw, layer_hash = land(3, 4)
        c.send(stream, upload(1, 2, f_bytes(1, gzip.compress(raw, mtime=0))))
        c.wait(stream, messages=1)
        acks = [parse(m) for m in c.messages(stream)]
        check("Chunks get an Ack with their seq: Done", len(acks) == 1 and one(acks[0], 1) == 1 and 2 in acks[0], acks)
        have = f_bytes(1, "minecraft:overworld") + f_bytes(2, f_sint(1, 3) + f_sint(2, 4) + f_fixed64(5, layer_hash)) + \
            f_bytes(2, f_sint(1, 3) + f_sint(2, 4) + f_fixed64(5, layer_hash ^ 1)) + \
            f_bytes(2, f_sint(1, 5) + f_sint(2, 4) + f_fixed64(5, layer_hash))
        c.send(stream, upload(2, 5, have))
        c.wait(stream, messages=2)
        acks = [parse(m) for m in c.messages(stream)]
        needed = parse(one(acks[1], 3, b"")) if len(acks) > 1 and 3 in acks[1] else None
        # A packed list of 1 and 2.
        check("Have: what the map has isn't needed, the rest is", needed is not None and one(acks[1], 1) == 2 and
              (needed.get(1) == [b"\x01\x02"] or needed.get(1) == [1, 2]), (acks[1:], needed))
        c.send(stream, upload(3, 2, f_bytes(1, raw)))
        c.wait(stream, messages=3)
        acks = [parse(m) for m in c.messages(stream)]
        refused = parse(one(acks[2], 4, b"")) if len(acks) > 2 else {}
        check("Chunks not in gzip: Refused BAD_BODY", len(acks) > 2 and one(acks[2], 1) == 3 and one(refused, 1) == 1, (acks[2:], refused))
        c.send(stream, upload(4, 2, f_bytes(1, gzip.compress(b"SMC1 but not really", mtime=0))))
        c.wait(stream, messages=4)
        acks = [parse(m) for m in c.messages(stream)]
        refused = parse(one(acks[3], 4, b"")) if len(acks) > 3 else {}
        check("Chunks the map can't read: Refused BAD_BODY, with its message", one(refused, 1) == 1 and one(refused, 2, b"") != b"", refused)
        c.send(stream, upload(0, 6, b""))
        c.pump(1)
        check("a Ping gets no Ack", len(c.messages(stream)) == 4, len(c.messages(stream)))
        c.send(stream, upload(0, 4, b""))
        c.pump(1.5)
        listed = players(binary, data, plain)
        check("Gone takes the marker away", "tester" not in listed and "No server" not in listed, listed)
        c.end(stream)
        c.wait(stream)
        code, fields = c.status(stream)
        check("the mod ending the stream ends the call with OK", code == 0, (code, fields))
        c.close()

        # Positions don't wait behind land, and the newest wins.
        c = Connection(port, ca)
        stream = c.open("Share", key)
        for i in range(4):
            raw, _ = land(100 + i, 0)
            c.send(stream, upload(10 + i, 2, f_bytes(1, gzip.compress(raw, mtime=0))))
        for x in range(1, 6):
            c.send(stream, upload(0, 3, position(x * 1000, 70, 0, 0)))
        c.wait(stream, messages=4, seconds=20)
        acks = [parse(m) for m in c.messages(stream)]
        check("four Chunks in flight, four Acks in order", [one(a, 1) for a in acks] == [10, 11, 12, 13], [one(a, 1) for a in acks])
        c.pump(1)
        check("the newest position is the marker", "5000" in players(binary, data, plain), players(binary, data, plain))
        c.end(stream)
        c.wait(stream)
        c.close()

        # Refusals of the whole stream
        c = Connection(port, ca)
        stream = c.open("Share", "not-a-key")
        raw, _ = land(0, 0)
        c.send(stream, upload(1, 2, f_bytes(1, gzip.compress(raw, mtime=0))))
        c.wait(stream)
        code, fields = c.status(stream)
        check("Share with a wrong key ends UNAUTHENTICATED, bad_key", code == 16 and fields.get("sharedmap-error") == "bad_key", (code, fields))
        c.close()
        c = Connection(port, ca)
        stream = c.open("Share", key, world="cd" * 32)
        c.send(stream, upload(1, 2, f_bytes(1, gzip.compress(raw, mtime=0))))
        c.wait(stream)
        code, fields = c.status(stream)
        check("Share for a server not on the list ends PERMISSION_DENIED, wrong_world",
              code == 7 and fields.get("sharedmap-error") == "wrong_world", (code, fields))
        c.close()
        c = Connection(port, ca)
        stream = c.open("Share", key, extra=[("grpc-encoding", "gzip")])
        c.send(stream, upload(0, 6, b""), compressed=True)
        c.wait(stream)
        code, fields = c.status(stream)
        check("compressed messages are UNIMPLEMENTED, and identity is offered", code == 12 and
              fields.get("grpc-accept-encoding") == "identity", (code, fields))
        c.close()
        subprocess.run([binary, "uploads", "pause"], capture_output=True, env=dict(os.environ, DATA_DIR=data))
        code, fields, _ = unary(port, ca, "Hello", f_int(1, 2), key)
        check("Hello while uploads are paused ends FAILED_PRECONDITION, not_open",
              code == 9 and fields.get("sharedmap-error") == "not_open", (code, fields))
        subprocess.run([binary, "uploads", "on"], capture_output=True, env=dict(os.environ, DATA_DIR=data))

        # The map's own pages are as before beside gRPC.
        code, *_ = curl("/api/layers")
        check("plain requests still pass through", code == 200, code)
        for p in (server, front):
            check(f"process {p.pid} is still up", p.poll() is None)
    finally:
        for p in (front, server):
            if p is not None and p.poll() is None:
                p.terminate()
                try:
                    p.wait(10)
                except subprocess.TimeoutExpired:
                    p.kill()
        shutil.rmtree(folder, ignore_errors=True)


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    run(os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2]))
    if base.FAILED:
        print(f"{len(base.FAILED)} failed")
        sys.exit(1)
    print("all passed")


if __name__ == "__main__":
    main()
