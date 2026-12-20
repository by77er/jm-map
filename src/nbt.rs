// Reads NBT, Minecraft's binary format for structured data, into the values json.rs uses, so one
// waypoint finder serves both formats. JourneyMap 6 keeps its waypoints in NBT
// (`waypoints/WaypointData.dat`): a compound of waypoints keyed by id, each with a `name`, a
// `pos` compound of x, y and z, `dimensions`, a signed ARGB `color` and `settings`.
//
// Integers become numbers and text becomes strings. Floating-point numbers and arrays become null,
// since nothing here needs them. A gzipped file is unpacked first.

use crate::json::Value;

const END: u8 = 0;
const BYTE: u8 = 1;
const SHORT: u8 = 2;
const INT: u8 = 3;
const LONG: u8 = 4;
const FLOAT: u8 = 5;
const DOUBLE: u8 = 6;
const BYTE_ARRAY: u8 = 7;
const STRING: u8 = 8;
const LIST: u8 = 9;
const COMPOUND: u8 = 10;
const INT_ARRAY: u8 = 11;
const LONG_ARRAY: u8 = 12;

const MAX_DEPTH: usize = 64;
// The largest file this unpacks, to bound what a bad size field can ask for.
const MAX_UNPACKED: usize = 64 * 1024 * 1024;

struct Reader<'a> {
    bytes: &'a [u8],
    at: usize,
}

impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        if n > self.bytes.len() - self.at {
            return None;
        }
        let part = &self.bytes[self.at..self.at + n];
        self.at += n;
        Some(part)
    }

    // A big-endian signed integer of `n` bytes, n at most 8.
    fn int(&mut self, n: usize) -> Option<i64> {
        let part = self.take(n)?;
        let mut v: u64 = 0;
        for &b in part {
            v = (v << 8) | b as u64;
        }
        // Sign-extend from n bytes.
        let shift = 64 - 8 * n as u32;
        Some(((v << shift) as i64) >> shift)
    }

    fn byte(&mut self) -> Option<u8> {
        Some(self.take(1)?[0])
    }

    // A length that the rest of the file could hold, at `size` bytes an item.
    fn length(&mut self, size: usize) -> Option<usize> {
        let n = self.int(4)?;
        if n < 0 {
            return Some(0);
        }
        let n = n as usize;
        if size > 0 && n > (self.bytes.len() - self.at) / size {
            return None;
        }
        Some(n)
    }

    fn string(&mut self) -> Option<String> {
        let n = self.int(2)? as u16 as usize;
        let part = self.take(n)?;
        // NBT uses Java's modified UTF-8, which matches UTF-8 for everything but NUL and characters
        // beyond the Basic Multilingual Plane. Those are rare in names; such a name is dropped.
        match String::from_utf8(part.to_vec()) {
            Ok(s) => Some(s),
            Err(_) => Some(String::new()),
        }
    }

    fn value(&mut self, tag: u8, depth: usize) -> Option<Value> {
        if depth > MAX_DEPTH {
            return None;
        }
        match tag {
            BYTE => Some(Value::Num(self.int(1)?)),
            SHORT => Some(Value::Num(self.int(2)?)),
            INT => Some(Value::Num(self.int(4)?)),
            LONG => Some(Value::Num(self.int(8)?)),
            FLOAT => {
                self.take(4)?;
                Some(Value::Null)
            }
            DOUBLE => {
                self.take(8)?;
                Some(Value::Null)
            }
            BYTE_ARRAY | INT_ARRAY | LONG_ARRAY => {
                let size = match tag {
                    BYTE_ARRAY => 1,
                    INT_ARRAY => 4,
                    _ => 8,
                };
                let n = self.length(size)?;
                self.take(n * size)?;
                Some(Value::Null)
            }
            STRING => Some(Value::Str(self.string()?)),
            LIST => {
                let item = self.byte()?;
                // Every item takes at least one byte, except in a list of ends, which holds nothing.
                let n = self.length(1)?;
                let mut items = Vec::new();
                if item != END {
                    for _ in 0..n {
                        items.push(self.value(item, depth + 1)?);
                    }
                }
                Some(Value::Arr(items))
            }
            COMPOUND => {
                let mut fields = Vec::new();
                loop {
                    let t = self.byte()?;
                    if t == END {
                        break;
                    }
                    let name = self.string()?;
                    let v = self.value(t, depth + 1)?;
                    fields.push((name, v));
                }
                Some(Value::Obj(fields))
            }
            _ => None,
        }
    }
}

// A gzip member's deflate data and the size it unpacks to, from RFC 1952's header and trailer.
fn gunzip(bytes: &[u8]) -> Option<Vec<u8>> {
    if bytes.len() < 18 || bytes[2] != 8 {
        return None;
    }
    let flags = bytes[3];
    let mut at = 10;
    if flags & 4 != 0 {
        if at + 2 > bytes.len() {
            return None;
        }
        at += 2 + (bytes[at] as usize | (bytes[at + 1] as usize) << 8);
    }
    for flag in [8u8, 16] {
        if flags & flag != 0 {
            while at < bytes.len() && bytes[at] != 0 {
                at += 1;
            }
            at += 1;
        }
    }
    if flags & 2 != 0 {
        at += 2;
    }
    if at > bytes.len() - 8 {
        return None;
    }
    let t = &bytes[bytes.len() - 4..];
    let size = t[0] as usize | (t[1] as usize) << 8 | (t[2] as usize) << 16 | (t[3] as usize) << 24;
    if size > MAX_UNPACKED {
        return None;
    }
    let mut out = vec![0u8; size];
    match codec::inflate(&bytes[at..bytes.len() - 8], &mut out) {
        Ok((_, written)) if written == size => Some(out),
        _ => None,
    }
}

pub fn parse(bytes: &[u8]) -> Option<Value> {
    if bytes.len() >= 2 && bytes[0] == 0x1f && bytes[1] == 0x8b {
        let unpacked = gunzip(bytes)?;
        return parse_plain(&unpacked);
    }
    parse_plain(bytes)
}

fn parse_plain(bytes: &[u8]) -> Option<Value> {
    let mut r = Reader { bytes, at: 0 };
    if r.byte()? != COMPOUND {
        return None;
    }
    r.string()?;
    r.value(COMPOUND, 0)
}
