// PNG reading and writing for map tiles, over Rattle's verified zlib codec
// (examples/zlib/variants/faster), which does the DEFLATE part.
//
// Reads 8-bit RGB and RGBA images without interlacing, which is what JourneyMap writes, and always
// writes 8-bit RGBA.

pub struct Image {
    pub width: usize,
    pub height: usize,
    // Row-major RGBA, 4 bytes a pixel.
    pub rgba: Vec<u8>,
}

impl Image {
    pub fn blank(width: usize, height: usize) -> Image {
        Image { width, height, rgba: vec![0u8; width * height * 4] }
    }
}

const SIGNATURE: [u8; 8] = [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];
// Larger images aren't map tiles, and would take too much memory to decode.
const MAX_SIDE: usize = 4096;

fn be32(b: &[u8], at: usize) -> Option<u32> {
    if at + 4 > b.len() {
        return None;
    }
    Some(((b[at] as u32) << 24) | ((b[at + 1] as u32) << 16) | ((b[at + 2] as u32) << 8) | (b[at + 3] as u32))
}

fn push32(out: &mut Vec<u8>, v: u32) {
    out.push((v >> 24) as u8);
    out.push((v >> 16) as u8);
    out.push((v >> 8) as u8);
    out.push(v as u8);
}

fn crc_table() -> [u32; 256] {
    let mut table = [0u32; 256];
    let mut n = 0;
    while n < 256 {
        let mut c = n as u32;
        let mut k = 0;
        while k < 8 {
            c = if c & 1 == 1 { 0xEDB88320 ^ (c >> 1) } else { c >> 1 };
            k += 1;
        }
        table[n] = c;
        n += 1;
    }
    table
}

fn crc32(table: &[u32; 256], parts: &[&[u8]]) -> u32 {
    let mut c: u32 = 0xFFFFFFFF;
    for part in parts {
        for &b in part.iter() {
            c = table[((c ^ b as u32) & 0xFF) as usize] ^ (c >> 8);
        }
    }
    c ^ 0xFFFFFFFF
}

fn adler32(data: &[u8]) -> u32 {
    let mut a: u32 = 1;
    let mut b: u32 = 0;
    for &x in data {
        a = (a + x as u32) % 65521;
        b = (b + a) % 65521;
    }
    (b << 16) | a
}

fn paeth(a: u8, b: u8, c: u8) -> u8 {
    let p = a as i32 + b as i32 - c as i32;
    let pa = (p - a as i32).abs();
    let pb = (p - b as i32).abs();
    let pc = (p - c as i32).abs();
    if pa <= pb && pa <= pc {
        a
    } else if pb <= pc {
        b
    } else {
        c
    }
}

pub fn decode(file: &[u8]) -> Option<Image> {
    if file.len() < 8 || file[..8] != SIGNATURE {
        return None;
    }
    let mut at = 8;
    let mut width = 0usize;
    let mut height = 0usize;
    let mut channels = 0usize;
    let mut zdata: Vec<u8> = Vec::new();
    let mut seen_header = false;
    loop {
        let len = be32(file, at)? as usize;
        if at + 12 + len > file.len() {
            return None;
        }
        let kind = &file[at + 4..at + 8];
        let body = &file[at + 8..at + 8 + len];
        if kind == b"IHDR" {
            if len != 13 {
                return None;
            }
            width = be32(body, 0)? as usize;
            height = be32(body, 4)? as usize;
            let depth = body[8];
            let color = body[9];
            let interlace = body[12];
            if depth != 8 || interlace != 0 || width == 0 || height == 0 || width > MAX_SIDE || height > MAX_SIDE {
                return None;
            }
            channels = match color {
                2 => 3,
                6 => 4,
                _ => return None,
            };
            seen_header = true;
        } else if kind == b"IDAT" {
            if !seen_header || zdata.len() + len > 64 * 1024 * 1024 {
                return None;
            }
            zdata.extend_from_slice(body);
        } else if kind == b"IEND" {
            break;
        }
        at += 12 + len;
    }
    if !seen_header || zdata.len() < 6 {
        return None;
    }
    // zlib: a 2-byte header (deflate, no preset dictionary), the stream, then Adler-32.
    // The codec gives (bytes written, bytes read).
    let cmf = zdata[0];
    let flg = zdata[1];
    if cmf & 0x0F != 8 || flg & 0x20 != 0 || ((cmf as u32) * 256 + flg as u32) % 31 != 0 {
        return None;
    }
    let stride = width * channels;
    let mut raw = vec![0u8; height * (stride + 1)];
    let written = match codec::inflate(&zdata[2..], &mut raw) {
        Ok((written, _)) => written,
        Err(_) => return None,
    };
    if written != raw.len() {
        return None;
    }

    // Undo each row's filter, in place, into `pixels`.
    let mut pixels = vec![0u8; height * stride];
    let mut y = 0;
    while y < height {
        let filter = raw[y * (stride + 1)];
        let src = y * (stride + 1) + 1;
        let row = y * stride;
        let mut i = 0;
        while i < stride {
            let x = raw[src + i];
            let a = if i >= channels { pixels[row + i - channels] } else { 0 };
            let b = if y > 0 { pixels[row - stride + i] } else { 0 };
            let c = if y > 0 && i >= channels { pixels[row - stride + i - channels] } else { 0 };
            pixels[row + i] = match filter {
                0 => x,
                1 => x.wrapping_add(a),
                2 => x.wrapping_add(b),
                3 => x.wrapping_add(((a as u16 + b as u16) / 2) as u8),
                4 => x.wrapping_add(paeth(a, b, c)),
                _ => return None,
            };
            i += 1;
        }
        y += 1;
    }

    if channels == 4 {
        return Some(Image { width, height, rgba: pixels });
    }
    let mut rgba = vec![0u8; width * height * 4];
    let mut p = 0;
    while p < width * height {
        rgba[p * 4] = pixels[p * 3];
        rgba[p * 4 + 1] = pixels[p * 3 + 1];
        rgba[p * 4 + 2] = pixels[p * 3 + 2];
        rgba[p * 4 + 3] = 255;
        p += 1;
    }
    Some(Image { width, height, rgba })
}

fn chunk(out: &mut Vec<u8>, table: &[u32; 256], kind: &[u8], body: &[u8]) {
    push32(out, body.len() as u32);
    out.extend_from_slice(kind);
    out.extend_from_slice(body);
    push32(out, crc32(table, &[kind, body]));
}

pub fn encode(image: &Image) -> Vec<u8> {
    let stride = image.width * 4;
    // Filter each row with Sub, which suits maps' runs of similar colour.
    let mut raw = vec![0u8; image.height * (stride + 1)];
    let mut y = 0;
    while y < image.height {
        let dst = y * (stride + 1);
        raw[dst] = 1;
        let row = y * stride;
        let mut i = 0;
        while i < stride {
            let left = if i >= 4 { image.rgba[row + i - 4] } else { 0 };
            raw[dst + 1 + i] = image.rgba[row + i].wrapping_sub(left);
            i += 1;
        }
        y += 1;
    }
    // The codec's bound on its output: deflate_bound n = n + 5 * (n / 65535 + 1).
    let mut deflated = vec![0u8; raw.len() + 5 * (raw.len() / 65535 + 1)];
    let n = codec::deflate(&raw, 6, &mut deflated);
    deflated.truncate(n);

    let mut z = Vec::new();
    z.push(0x78);
    z.push(0x9C);
    z.extend_from_slice(&deflated);
    push32(&mut z, adler32(&raw));

    let table = crc_table();
    let mut header = Vec::new();
    push32(&mut header, image.width as u32);
    push32(&mut header, image.height as u32);
    header.extend_from_slice(&[8, 6, 0, 0, 0]);

    let mut out = Vec::new();
    out.extend_from_slice(&SIGNATURE);
    chunk(&mut out, &table, b"IHDR", &header);
    chunk(&mut out, &table, b"IDAT", &z);
    chunk(&mut out, &table, b"IEND", &[]);
    out
}

// Shrinks up to four equal square images, laid out as [top left, top right, bottom left,
// bottom right], into one image of the same size. Each output pixel averages a 2×2 block, weighted
// by alpha so that unexplored (transparent) pixels don't darken their neighbours.
pub fn shrink(side: usize, quads: &[Option<Image>; 4]) -> Image {
    let mut out = Image::blank(side, side);
    let half = side / 2;
    let mut q = 0;
    while q < 4 {
        if let Some(src) = &quads[q] {
            if src.width == side && src.height == side {
                let ox = (q % 2) * half;
                let oy = (q / 2) * half;
                let mut y = 0;
                while y < half {
                    let mut x = 0;
                    while x < half {
                        let mut sum = [0u32; 3];
                        let mut alpha: u32 = 0;
                        let mut k = 0;
                        while k < 4 {
                            let sx = x * 2 + k % 2;
                            let sy = y * 2 + k / 2;
                            let p = (sy * side + sx) * 4;
                            let a = src.rgba[p + 3] as u32;
                            sum[0] += src.rgba[p] as u32 * a;
                            sum[1] += src.rgba[p + 1] as u32 * a;
                            sum[2] += src.rgba[p + 2] as u32 * a;
                            alpha += a;
                            k += 1;
                        }
                        let d = ((oy + y) * side + ox + x) * 4;
                        if alpha > 0 {
                            out.rgba[d] = (sum[0] / alpha) as u8;
                            out.rgba[d + 1] = (sum[1] / alpha) as u8;
                            out.rgba[d + 2] = (sum[2] / alpha) as u8;
                            out.rgba[d + 3] = ((alpha + 2) / 4) as u8;
                        }
                        x += 1;
                    }
                    y += 1;
                }
            }
        }
        q += 1;
    }
    out
}
