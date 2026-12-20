// A small JSON reader for JourneyMap's files, and helpers for writing JSON.
// Numbers are read as whole blocks (i64), since coordinates and colours are all this needs.

pub enum Value {
    Null,
    Bool(bool),
    Num(i64),
    Str(String),
    Arr(Vec<Value>),
    Obj(Vec<(String, Value)>),
}

impl Value {
    pub fn get(&self, key: &str) -> Option<&Value> {
        match self {
            Value::Obj(fields) => {
                for (k, v) in fields.iter() {
                    if k.as_str() == key {
                        return Some(v);
                    }
                }
                None
            }
            _ => None,
        }
    }

    pub fn num(&self) -> Option<i64> {
        match self {
            Value::Num(n) => Some(*n),
            _ => None,
        }
    }

    pub fn text(&self) -> Option<&str> {
        match self {
            Value::Str(s) => Some(s.as_str()),
            _ => None,
        }
    }
}

struct Reader<'a> {
    bytes: &'a [u8],
    at: usize,
    depth: usize,
}

pub fn parse(bytes: &[u8]) -> Option<Value> {
    let mut r = Reader { bytes, at: 0, depth: 0 };
    // Skip a UTF-8 byte order mark.
    if bytes.len() >= 3 && bytes[0] == 0xEF && bytes[1] == 0xBB && bytes[2] == 0xBF {
        r.at = 3;
    }
    let v = r.value()?;
    r.space();
    if r.at == r.bytes.len() { Some(v) } else { None }
}

impl<'a> Reader<'a> {
    fn peek(&self) -> Option<u8> {
        if self.at < self.bytes.len() { Some(self.bytes[self.at]) } else { None }
    }

    fn space(&mut self) {
        while let Some(c) = self.peek() {
            if c == b' ' || c == b'\n' || c == b'\r' || c == b'\t' {
                self.at += 1;
            } else {
                break;
            }
        }
    }

    fn word(&mut self, w: &[u8]) -> bool {
        if self.bytes.len() - self.at >= w.len() && &self.bytes[self.at..self.at + w.len()] == w {
            self.at += w.len();
            true
        } else {
            false
        }
    }

    fn value(&mut self) -> Option<Value> {
        self.space();
        if self.depth > 64 {
            return None;
        }
        match self.peek()? {
            b'{' => {
                self.at += 1;
                self.depth += 1;
                let mut fields = Vec::new();
                self.space();
                if self.peek() == Some(b'}') {
                    self.at += 1;
                    self.depth -= 1;
                    return Some(Value::Obj(fields));
                }
                loop {
                    self.space();
                    let key = self.string()?;
                    self.space();
                    if self.peek()? != b':' {
                        return None;
                    }
                    self.at += 1;
                    let v = self.value()?;
                    fields.push((key, v));
                    self.space();
                    match self.peek()? {
                        b',' => self.at += 1,
                        b'}' => {
                            self.at += 1;
                            break;
                        }
                        _ => return None,
                    }
                }
                self.depth -= 1;
                Some(Value::Obj(fields))
            }
            b'[' => {
                self.at += 1;
                self.depth += 1;
                let mut items = Vec::new();
                self.space();
                if self.peek() == Some(b']') {
                    self.at += 1;
                    self.depth -= 1;
                    return Some(Value::Arr(items));
                }
                loop {
                    let v = self.value()?;
                    items.push(v);
                    self.space();
                    match self.peek()? {
                        b',' => self.at += 1,
                        b']' => {
                            self.at += 1;
                            break;
                        }
                        _ => return None,
                    }
                }
                self.depth -= 1;
                Some(Value::Arr(items))
            }
            b'"' => Some(Value::Str(self.string()?)),
            b't' => if self.word(b"true") { Some(Value::Bool(true)) } else { None },
            b'f' => if self.word(b"false") { Some(Value::Bool(false)) } else { None },
            b'n' => if self.word(b"null") { Some(Value::Null) } else { None },
            _ => self.number(),
        }
    }

    // Reads a number and keeps its whole part, rounded toward minus infinity, as a block coordinate is.
    fn number(&mut self) -> Option<Value> {
        let mut negative = false;
        if self.peek() == Some(b'-') {
            negative = true;
            self.at += 1;
        }
        let mut whole: i64 = 0;
        let mut digits = 0;
        while let Some(c) = self.peek() {
            if c >= b'0' && c <= b'9' {
                if whole < 100_000_000_000_000 {
                    whole = whole * 10 + (c - b'0') as i64;
                }
                digits += 1;
                self.at += 1;
            } else {
                break;
            }
        }
        if digits == 0 {
            return None;
        }
        let mut fraction = false;
        if self.peek() == Some(b'.') {
            self.at += 1;
            while let Some(c) = self.peek() {
                if c >= b'0' && c <= b'9' {
                    if c != b'0' {
                        fraction = true;
                    }
                    self.at += 1;
                } else {
                    break;
                }
            }
        }
        if self.peek() == Some(b'e') || self.peek() == Some(b'E') {
            // Exponents don't occur in JourneyMap's files; skip them.
            self.at += 1;
            if self.peek() == Some(b'+') || self.peek() == Some(b'-') {
                self.at += 1;
            }
            while let Some(c) = self.peek() {
                if c >= b'0' && c <= b'9' { self.at += 1; } else { break; }
            }
        }
        let mut n = whole;
        if negative {
            n = -whole;
            if fraction {
                n -= 1;
            }
        }
        Some(Value::Num(n))
    }

    fn hex(&mut self) -> Option<u32> {
        let mut v: u32 = 0;
        let mut i = 0;
        while i < 4 {
            let c = self.peek()?;
            let d = if c >= b'0' && c <= b'9' {
                (c - b'0') as u32
            } else if c >= b'a' && c <= b'f' {
                (c - b'a') as u32 + 10
            } else if c >= b'A' && c <= b'F' {
                (c - b'A') as u32 + 10
            } else {
                return None;
            };
            v = v * 16 + d;
            self.at += 1;
            i += 1;
        }
        Some(v)
    }

    fn string(&mut self) -> Option<String> {
        if self.peek()? != b'"' {
            return None;
        }
        self.at += 1;
        let mut out: Vec<u8> = Vec::new();
        loop {
            let c = self.peek()?;
            self.at += 1;
            if c == b'"' {
                break;
            }
            if c != b'\\' {
                out.push(c);
                continue;
            }
            let e = self.peek()?;
            self.at += 1;
            match e {
                b'"' => out.push(b'"'),
                b'\\' => out.push(b'\\'),
                b'/' => out.push(b'/'),
                b'b' => out.push(8),
                b'f' => out.push(12),
                b'n' => out.push(b'\n'),
                b'r' => out.push(b'\r'),
                b't' => out.push(b'\t'),
                b'u' => {
                    let mut code = self.hex()?;
                    if code >= 0xD800 && code < 0xDC00 && self.word(b"\\u") {
                        let low = self.hex()?;
                        if low >= 0xDC00 && low < 0xE000 {
                            code = 0x10000 + ((code - 0xD800) << 10) + (low - 0xDC00);
                        }
                    }
                    push_utf8(&mut out, code);
                }
                _ => return None,
            }
        }
        String::from_utf8(out).ok()
    }
}

fn push_utf8(out: &mut Vec<u8>, code: u32) {
    if code < 0x80 {
        out.push(code as u8);
    } else if code < 0x800 {
        out.push((0xC0 | (code >> 6)) as u8);
        out.push((0x80 | (code & 0x3F)) as u8);
    } else if code < 0x10000 {
        if code >= 0xD800 && code < 0xE000 {
            // A lone surrogate: write the replacement character.
            push_utf8(out, 0xFFFD);
            return;
        }
        out.push((0xE0 | (code >> 12)) as u8);
        out.push((0x80 | ((code >> 6) & 0x3F)) as u8);
        out.push((0x80 | (code & 0x3F)) as u8);
    } else if code < 0x110000 {
        out.push((0xF0 | (code >> 18)) as u8);
        out.push((0x80 | ((code >> 12) & 0x3F)) as u8);
        out.push((0x80 | ((code >> 6) & 0x3F)) as u8);
        out.push((0x80 | (code & 0x3F)) as u8);
    } else {
        push_utf8(out, 0xFFFD);
    }
}

pub fn raw(out: &mut Vec<u8>, s: &str) {
    out.extend_from_slice(s.as_bytes());
}

// Appends `s` to `out` as a quoted JSON string.
pub fn quote(out: &mut Vec<u8>, s: &str) {
    out.push(b'"');
    for &b in s.as_bytes() {
        if b == b'"' {
            raw(out, "\\\"");
        } else if b == b'\\' {
            raw(out, "\\\\");
        } else if b == b'<' {
            raw(out, "\\u003c");
        } else if b < 0x20 {
            raw(out, "\\u00");
            let hex = b"0123456789abcdef";
            out.push(hex[(b >> 4) as usize]);
            out.push(hex[(b & 15) as usize]);
        } else {
            out.push(b);
        }
    }
    out.push(b'"');
}

pub fn int(out: &mut Vec<u8>, n: i64) {
    let mut digits: Vec<u8> = Vec::new();
    let negative = n < 0;
    // Work in negatives so that i64::MIN doesn't overflow.
    let mut m = if negative { n } else { -n };
    if m == 0 {
        digits.push(b'0');
    }
    while m != 0 {
        digits.push(b'0' + (-(m % 10)) as u8);
        m /= 10;
    }
    if negative {
        out.push(b'-');
    }
    let mut i = digits.len();
    while i > 0 {
        i -= 1;
        out.push(digits[i]);
    }
}
