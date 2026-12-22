#!/usr/bin/env python3
"""Friends' faces for the map's player markers, from their Minecraft skins.

The map server can't reach Mojang itself (Rattle has no HTTPS client and can't start programs), so
this does, and leaves each face where the server serves it from: DATA_DIR/faces/<friend id>.png, the
8x8 face with the hat layer over it. Visitors of the map never contact Mojang, and only names of
friends on the list are ever sent there.

  faces.py refresh            fetch the faces that are missing or older than a day (play/ runs this hourly)
  faces.py missing            fetch only the faces that are missing, as soon as a friend comes; run it often
                              (play/ runs it every 30 s). A failure waits 1 minute, then 2, 4… up to a day
  faces.py set NAME UUID      fix whose skin a friend's face is, by the player's UUID
  faces.py check NAME         say whether NAME is a Minecraft name, and its UUID

A friend's UUID is looked up once, from their name on the friends list, and kept in uploads/uuids, so
the face stays theirs if the name later goes to someone else. A name that isn't a Minecraft player's
gets no face; the map then draws a plain marker. Settings: DATA_DIR (default ~/.local/share/jm-map),
and for tests MOJANG_API, MOJANG_SESSION and MOJANG_TEXTURES, the bases of Mojang's three hosts.
"""
import base64, json, os, re, struct, subprocess, sys, time, zlib

DATA = os.environ.get('DATA_DIR') or os.path.expanduser('~/.local/share/jm-map')
FACES = os.path.join(DATA, 'faces')
# Kept with what is backed up: a face can be fetched again, but whose it is can't be looked up again.
UUIDS = os.path.join(DATA, 'uploads', 'uuids')
API = os.environ.get('MOJANG_API', 'https://api.mojang.com')
SESSION = os.environ.get('MOJANG_SESSION', 'https://sessionserver.mojang.com')
TEXTURES = os.environ.get('MOJANG_TEXTURES', 'https://textures.minecraft.net')
DAY = 24 * 3600
NAME = re.compile(r'^[A-Za-z0-9_]{1,16}$')
UUID = re.compile(r'^[0-9a-f]{32}$')
# Mojang allows about 600 requests in 10 minutes; this stays far below.
PAUSE = float(os.environ.get('MOJANG_PAUSE', '1.0'))


def say(text):
    print(text, file=sys.stderr)


def fetch(url, most=200_000):
    """The body of a GET, or None if it isn't 200. curl does the TLS."""
    r = subprocess.run(['curl', '-sS', '--proto', '=https,http', '--max-time', '15', '--max-filesize', str(most),
                        '-A', 'jm-map', '-w', '\n%{http_code}', url], capture_output=True)
    time.sleep(PAUSE)
    body, _, code = r.stdout.rpartition(b'\n')
    return body if r.returncode == 0 and code == b'200' else None


def friends():
    """(id, name) of each active friend."""
    out = []
    try:
        lines = open(os.path.join(DATA, 'uploads', 'friends'), encoding='utf-8').read().splitlines()
    except OSError:
        return out
    for line in lines:
        parts = line.split('\t')
        if len(parts) >= 5 and parts[3] == 'active' and re.fullmatch(r'[a-z2-7]{8}', parts[0]):
            out.append((parts[0], parts[4]))
    return out


def save(path, data):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    part = f'{path}.{os.getpid()}.part'
    with open(part, 'wb') as f:
        f.write(data)
    os.replace(part, path)


def uuids():
    try:
        return dict(l.split('\t')[:2] for l in open(UUIDS).read().splitlines() if '\t' in l)
    except OSError:
        return {}


def save_uuids(known):
    save(UUIDS, ''.join(f'{k}\t{v}\n' for k, v in sorted(known.items())).encode())


def uuid_of(name):
    if not NAME.match(name):
        return None
    body = fetch(f'{API}/users/profiles/minecraft/{name}')
    try:
        u = json.loads(body)['id'].lower() if body else None
    except (ValueError, KeyError, TypeError, AttributeError):
        return None
    return u if u and UUID.match(u) else None


def skin_url(uuid):
    body = fetch(f'{SESSION}/session/minecraft/profile/{uuid}')
    try:
        props = json.loads(body)['properties']
        value = next(p['value'] for p in props if p['name'] == 'textures')
        url = json.loads(base64.b64decode(value))['textures']['SKIN']['url']
    except (ValueError, KeyError, TypeError, StopIteration):
        return None
    # Only ever Mojang's texture host, and over HTTPS (it gives http:// addresses).
    m = re.fullmatch(r'https?://textures\.minecraft\.net/texture/([0-9a-f]{20,80})', url)
    return f'{TEXTURES}/texture/{m.group(1)}' if m else None


def read_png(data):
    """A PNG's width, height and RGBA rows, for 8-bit RGB, RGBA and palette images."""
    if data[:8] != b'\x89PNG\r\n\x1a\n':
        raise ValueError('not a PNG')
    i, idat, palette, alpha = 8, b'', None, b''
    while i < len(data):
        n, kind = struct.unpack('>I4s', data[i:i + 8])
        chunk = data[i + 8:i + 8 + n]
        if kind == b'IHDR':
            w, h, depth, ctype, _, _, interlace = struct.unpack('>IIBBBBB', chunk)
        elif kind == b'PLTE':
            palette = chunk
        elif kind == b'tRNS':
            alpha = chunk
        elif kind == b'IDAT':
            idat += chunk
        i += 12 + n
    if depth != 8 or interlace or ctype not in (2, 3, 6) or w > 512 or h > 512:
        raise ValueError('an unusual PNG')
    bpp = {2: 3, 3: 1, 6: 4}[ctype]
    raw = zlib.decompress(idat)
    stride = w * bpp
    rows, prev = [], bytearray(stride)
    for y in range(h):
        f = raw[y * (stride + 1)]
        line = bytearray(raw[y * (stride + 1) + 1:(y + 1) * (stride + 1)])
        for x in range(stride):
            a = line[x - bpp] if x >= bpp else 0
            b = prev[x]
            c = prev[x - bpp] if x >= bpp else 0
            if f == 1: line[x] = (line[x] + a) & 255
            elif f == 2: line[x] = (line[x] + b) & 255
            elif f == 3: line[x] = (line[x] + (a + b) // 2) & 255
            elif f == 4:
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                line[x] = (line[x] + (a if pa <= pb and pa <= pc else b if pb <= pc else c)) & 255
        prev = line
        if ctype == 6:
            rows.append(bytes(line))
        elif ctype == 2:
            rows.append(b''.join(bytes(line[k:k + 3]) + b'\xff' for k in range(0, stride, 3)))
        else:
            rows.append(b''.join(palette[3 * v:3 * v + 3] + (alpha[v:v + 1] or b'\xff') for v in line))
    return w, h, rows


def write_png(w, h, rows):
    def chunk(kind, body):
        return struct.pack('>I', len(body)) + kind + body + struct.pack('>I', zlib.crc32(kind + body))
    raw = b''.join(b'\x00' + r for r in rows)
    return b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', w, h, 8, 6, 0, 0, 0)) + chunk(b'IDAT', zlib.compress(raw, 9)) + chunk(b'IEND', b'')


def face_of(skin):
    """The 8x8 face, with the hat layer over it where the hat isn't see-through."""
    w, h, rows = read_png(skin)
    if w != 64 or h not in (32, 64):
        raise ValueError('not a skin')
    out = []
    for y in range(8, 16):
        line = bytearray()
        for x in range(8, 16):
            face = rows[y][4 * x:4 * x + 3]
            hat = rows[y][4 * (x + 32):4 * (x + 32) + 4]
            line += (hat[:3] if hat[3] >= 128 else face) + b'\xff'
        out.append(bytes(line))
    return write_png(8, 8, out)


def waits(fid):
    """Whether a friend whose face couldn't be had is still to wait (`missing`): 1 minute after the first
    failure, twice that after each one more, at most a day."""
    try:
        path = os.path.join(FACES, f'{fid}.failed')
        times = int(open(path).read() or '1')
        return time.time() - os.path.getmtime(path) < min(60 * 2 ** min(times - 1, 20), DAY)
    except (OSError, ValueError):
        return False


def failed(fid):
    path = os.path.join(FACES, f'{fid}.failed')
    try:
        times = int(open(path).read() or '0')
    except (OSError, ValueError):
        times = 0
    save(path, str(times + 1).encode())


def refresh(force=False, missing=False):
    known = uuids()
    changed = False
    for fid, name in friends():
        path = os.path.join(FACES, f'{fid}.png')
        if missing and (os.path.exists(path) or waits(fid)):
            continue
        if not force and os.path.exists(path) and time.time() - os.path.getmtime(path) < DAY:
            continue
        if fid not in known:
            # A name that Mojang didn't know is asked about again only a day later.
            tried = os.path.join(FACES, f'{fid}.unknown')
            if not force and not missing and os.path.exists(tried) and time.time() - os.path.getmtime(tried) < DAY:
                continue
            u = uuid_of(name)
            if not u:
                save(tried, b'')
                failed(fid)
                say(f'faces: {name} is no Minecraft name that Mojang knows; their marker stays plain. `faces.py set {name} UUID` fixes it')
                continue
            known[fid] = u
            changed = True
        url = skin_url(known[fid])
        skin = fetch(url, 100_000) if url else None
        try:
            face = face_of(skin) if skin else None
        except (ValueError, struct.error, zlib.error, IndexError):
            face = None
        if face:
            save(path, face)
            try:
                os.remove(os.path.join(FACES, f'{fid}.failed'))
            except OSError:
                pass
        else:
            failed(fid)
            say(f'faces: no skin for {name} now; the last face stays, or the marker stays plain')
    if changed:
        save_uuids(known)


def main(args):
    if args == ['refresh'] or args == ['refresh', '--all']:
        refresh(force=len(args) == 2)
    elif args == ['missing']:
        refresh(missing=True)
    elif len(args) == 3 and args[0] == 'set':
        name, u = args[1], args[2].replace('-', '').lower()
        fid = next((i for i, n in friends() if n == name), None)
        if not fid or not UUID.match(u):
            say('No friend of that name, or that is no UUID.')
            return 1
        known = uuids()
        known[fid] = u
        save_uuids(known)
        try:
            os.remove(os.path.join(FACES, f'{fid}.png'))
        except OSError:
            pass
        refresh()
    elif len(args) == 2 and args[0] == 'check':
        u = uuid_of(args[1])
        print(u if u else f'{args[1]} is no Minecraft name that Mojang knows.')
        return 0 if u else 1
    else:
        print(__doc__.strip())
        return 2
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
