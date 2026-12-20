// Reads the screenshot log, minecraft-coordinates.md: a Markdown table with the columns
// | Screenshot | Dimension | Biome | X | Y | Z | Notes |

use crate::json;

pub struct Spot {
    pub shot: String,
    pub dim: String,
    pub biome: String,
    pub x: i64,
    pub y: i64,
    pub z: i64,
    pub notes: String,
}

fn trim(s: &str) -> &str {
    let b = s.as_bytes();
    let mut start = 0;
    let mut end = b.len();
    while start < end && (b[start] == b' ' || b[start] == b'\t') {
        start += 1;
    }
    while end > start && (b[end - 1] == b' ' || b[end - 1] == b'\t' || b[end - 1] == b'\r') {
        end -= 1;
    }
    &s[start..end]
}

fn int(s: &str) -> Option<i64> {
    let b = s.as_bytes();
    if b.is_empty() || b.len() > 9 {
        return None;
    }
    let (negative, digits) = if b[0] == b'-' { (true, &b[1..]) } else { (false, b) };
    if digits.is_empty() {
        return None;
    }
    let mut n: i64 = 0;
    for &c in digits {
        if c < b'0' || c > b'9' {
            return None;
        }
        n = n * 10 + (c - b'0') as i64;
    }
    Some(if negative { -n } else { n })
}

pub fn parse(text: &str) -> Vec<Spot> {
    let mut out = Vec::new();
    for line in text.lines() {
        let line = trim(line);
        if !line.starts_with("|") {
            continue;
        }
        let cells: Vec<&str> = line.split('|').collect();
        // A row "| a | b | ... | g |" splits into ["", a, b, ..., g, ""].
        if cells.len() < 9 {
            continue;
        }
        let x = int(trim(cells[4]));
        let y = int(trim(cells[5]));
        let z = int(trim(cells[6]));
        if let (Some(x), Some(y), Some(z)) = (x, y, z) {
            // Notes may themselves contain "|"; rejoin the rest.
            let mut notes = String::new();
            let mut i = 7;
            while i + 1 < cells.len() {
                if i > 7 {
                    notes.push('|');
                }
                notes.push_str(cells[i]);
                i += 1;
            }
            out.push(Spot {
                shot: String::from(trim(cells[1])),
                dim: String::from(trim(cells[2])),
                biome: String::from(trim(cells[3])),
                x,
                y,
                z,
                notes: String::from(trim(notes.as_str())),
            });
        }
    }
    out
}

pub fn to_json(spots: &[Spot]) -> Vec<u8> {
    let mut out = Vec::new();
    out.push(b'[');
    for (i, s) in spots.iter().enumerate() {
        if i > 0 {
            out.push(b',');
        }
        json::raw(&mut out, "{\"shot\":");
        json::quote(&mut out, s.shot.as_str());
        json::raw(&mut out, ",\"dim\":");
        json::quote(&mut out, s.dim.as_str());
        json::raw(&mut out, ",\"biome\":");
        json::quote(&mut out, s.biome.as_str());
        json::raw(&mut out, ",\"x\":");
        json::int(&mut out, s.x);
        json::raw(&mut out, ",\"y\":");
        json::int(&mut out, s.y);
        json::raw(&mut out, ",\"z\":");
        json::int(&mut out, s.z);
        json::raw(&mut out, ",\"notes\":");
        json::quote(&mut out, s.notes.as_str());
        out.push(b'}');
    }
    out.push(b']');
    out
}
