// jm-map: serves a web map of what JourneyMap has saved, plus its waypoints and the
// screenshot coordinate log, written in Rattle's Rust dialect.
//
// Settings come from the environment:
//   JM_DATA      JourneyMap's data folder (…/minecraft/journeymap/data)
//   COORDS_FILE  the screenshot log, minecraft-coordinates.md
//   CACHE_DIR    where thumbnails are kept (default ~/.cache/jm-map)
//   PORT         the port to listen on at 127.0.0.1 (default 8095)
//
// Routes (GET and HEAD only):
//   /, /style.css, /pkg/viewer.js, /pkg/viewer_bg.wasm   the viewer, built into the binary
//   /api/layers                      every tile folder and the tiles in it
//   /api/waypoints                   JourneyMap's waypoints
//   /api/coords                      rows of the screenshot log
//   /tiles/<folders…>/<x>,<z>.png    one tile
//   /thumbs/<level>/<folders…>/<x>,<z>.png   a tile of 2^level × 2^level tiles, shrunk to one

// Generated at build time by tools/embed.sh: the page and the viewer, as byte arrays.
mod assets;
mod coords;
mod journeymap;
mod json;
mod png;
mod thumbs;

use std::env;
use std::fs;
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::PathBuf;
use std::time::Duration;

struct Config {
    jm_data: PathBuf,
    coords_file: PathBuf,
    cache_dir: PathBuf,
}

struct Response {
    status: &'static str,
    content_type: &'static str,
    cache: &'static str,
    body: Vec<u8>,
}

fn setting(name: &str, default: &str) -> String {
    match env::var(name) {
        Ok(v) => v,
        Err(_) => String::from(default),
    }
}

fn text(status: &'static str, message: &str) -> Response {
    let mut body = Vec::new();
    body.extend_from_slice(message.as_bytes());
    body.push(b'\n');
    Response { status, content_type: "text/plain; charset=utf-8", cache: "no-store", body }
}

fn json_response(body: Vec<u8>) -> Response {
    Response { status: "200 OK", content_type: "application/json", cache: "no-cache", body }
}

fn hex_digit(c: u8) -> Option<u8> {
    if c >= b'0' && c <= b'9' {
        Some(c - b'0')
    } else if c >= b'a' && c <= b'f' {
        Some(c - b'a' + 10)
    } else if c >= b'A' && c <= b'F' {
        Some(c - b'A' + 10)
    } else {
        None
    }
}

// Decodes %XX escapes in one path segment. Refuses anything that could leave the data folder.
fn segment(raw: &[u8]) -> Option<String> {
    let mut out: Vec<u8> = Vec::new();
    let mut i = 0;
    while i < raw.len() {
        let c = raw[i];
        if c == b'%' {
            if i + 2 >= raw.len() {
                return None;
            }
            let hi = hex_digit(raw[i + 1])?;
            let lo = hex_digit(raw[i + 2])?;
            out.push(hi * 16 + lo);
            i += 3;
        } else {
            out.push(c);
            i += 1;
        }
    }
    if out.is_empty() || out[0] == b'.' || out.len() > 200 {
        return None;
    }
    for &c in out.iter() {
        if c == b'/' || c == b'\\' || c < 0x20 || c == 0x7F || c == b':' {
            return None;
        }
    }
    String::from_utf8(out).ok()
}

fn tile(config: &Config, rest: &[u8]) -> Response {
    let mut path = config.jm_data.clone();
    let parts: Vec<&[u8]> = rest.split(|&c| c == b'/').collect();
    if parts.len() < 2 || parts.len() > 8 {
        return text("404 Not Found", "no such tile");
    }
    for (i, part) in parts.iter().enumerate() {
        let name = match segment(part) {
            Some(n) => n,
            None => return text("400 Bad Request", "bad path"),
        };
        if i + 1 == parts.len() && journeymap::tile_name(name.as_str()).is_none() {
            return text("404 Not Found", "no such tile");
        }
        path.push(name.as_str());
    }
    match fs::read(&path) {
        Ok(body) => Response { status: "200 OK", content_type: "image/png", cache: "public, max-age=60", body },
        Err(_) => text("404 Not Found", "no such tile"),
    }
}

// /thumbs/<level>/<folders…>/<x>,<z>.png
fn thumb(config: &Config, rest: &[u8]) -> Response {
    let parts: Vec<&[u8]> = rest.split(|&c| c == b'/').collect();
    if parts.len() < 3 || parts.len() > 9 {
        return text("404 Not Found", "no such tile");
    }
    let level = match segment(parts[0]) {
        Some(l) => match l.as_str() {
            "1" => 1, "2" => 2, "3" => 3, "4" => 4, "5" => 5, "6" => 6,
            _ => return text("404 Not Found", "no such level"),
        },
        None => return text("400 Bad Request", "bad path"),
    };
    let mut folders: Vec<String> = Vec::new();
    let mut i = 1;
    while i + 1 < parts.len() {
        match segment(parts[i]) {
            Some(n) => folders.push(n),
            None => return text("400 Bad Request", "bad path"),
        }
        i += 1;
    }
    let name = match segment(parts[parts.len() - 1]) {
        Some(n) => n,
        None => return text("400 Bad Request", "bad path"),
    };
    let (x, z) = match journeymap::tile_name(name.as_str()) {
        Some(t) => t,
        None => return text("404 Not Found", "no such tile"),
    };
    let mut source = config.jm_data.clone();
    let mut cache = config.cache_dir.clone();
    for f in folders.iter() {
        source.push(f.as_str());
        cache.push(f.as_str());
    }
    match thumbs::get(&source, &cache, level, x, z) {
        Some(body) => Response { status: "200 OK", content_type: "image/png", cache: "public, max-age=60", body },
        None => text("404 Not Found", "no such tile"),
    }
}


fn route(config: &Config, path: &[u8]) -> Response {
    // Drop the query string.
    let mut end = path.len();
    for (i, &c) in path.iter().enumerate() {
        if c == b'?' || c == b'#' {
            end = i;
            break;
        }
    }
    let path = &path[..end];
    let page: &[u8] = if path == b"/index.html" { b"/" } else { path };
    if let Some((body, content_type)) = assets::find(page) {
        return Response { status: "200 OK", content_type, cache: "no-cache", body: body.to_vec() };
    }
    if path == b"/api/layers" {
        let layers = journeymap::layers(&config.jm_data);
        return json_response(journeymap::layers_json(&layers));
    }
    if path == b"/api/waypoints" {
        let points = journeymap::waypoints(&config.jm_data);
        return json_response(journeymap::waypoints_json(&points));
    }
    if path == b"/api/coords" {
        let spots = match fs::read(&config.coords_file) {
            Ok(bytes) => match String::from_utf8(bytes) {
                Ok(s) => coords::parse(s.as_str()),
                Err(_) => Vec::new(),
            },
            Err(_) => Vec::new(),
        };
        return json_response(coords::to_json(&spots));
    }
    if path.len() > 7 && &path[..7] == b"/tiles/" {
        return tile(config, &path[7..]);
    }
    if path.len() > 8 && &path[..8] == b"/thumbs/" {
        return thumb(config, &path[8..]);
    }
    text("404 Not Found", "not found")
}

// A 64-bit FNV-1a hash of the body, as a quoted ETag.
fn etag(body: &[u8]) -> Vec<u8> {
    let mut h: u64 = 0xcbf29ce484222325;
    for &b in body {
        h = (h ^ b as u64).wrapping_mul(0x100000001b3);
    }
    let hex = b"0123456789abcdef";
    let mut out = Vec::new();
    out.push(b'"');
    let mut shift: u32 = 64;
    while shift > 0 {
        shift -= 4;
        out.push(hex[((h >> shift) & 15) as usize]);
    }
    out.push(b'"');
    out
}

fn lower(c: u8) -> u8 {
    if c >= b'A' && c <= b'Z' { c + 32 } else { c }
}

// The value of the header `name` (given in lower case), if the request has it.
fn header<'a>(head: &'a [u8], name: &[u8]) -> Option<&'a [u8]> {
    for line in head.split(|&c| c == b'\n') {
        let line = if line.last() == Some(&b'\r') { &line[..line.len() - 1] } else { line };
        if line.len() <= name.len() || line[name.len()] != b':' {
            continue;
        }
        let mut same = true;
        let mut i = 0;
        while i < name.len() {
            if lower(line[i]) != name[i] {
                same = false;
                break;
            }
            i += 1;
        }
        if same {
            let mut v = &line[name.len() + 1..];
            while v.first() == Some(&b' ') || v.first() == Some(&b'\t') {
                v = &v[1..];
            }
            return Some(v);
        }
    }
    None
}

// Whether If-None-Match names this ETag. Cloudflare may weaken ETags (W/"..") when it compresses
// a response, so weak and strong forms match alike, as RFC 9110 has for If-None-Match.
fn matches(if_none_match: &[u8], tag: &[u8]) -> bool {
    for item in if_none_match.split(|&c| c == b',') {
        let mut t = item;
        while t.first() == Some(&b' ') {
            t = &t[1..];
        }
        while t.last() == Some(&b' ') {
            t = &t[..t.len() - 1];
        }
        if t == b"*" {
            return true;
        }
        if t.len() > 2 && t[0] == b'W' && t[1] == b'/' {
            t = &t[2..];
        }
        if t == tag {
            return true;
        }
    }
    false
}

fn find_end(buf: &[u8]) -> Option<usize> {
    if buf.len() < 4 {
        return None;
    }
    let mut i = 0;
    while i + 3 < buf.len() {
        if buf[i] == b'\r' && buf[i + 1] == b'\n' && buf[i + 2] == b'\r' && buf[i + 3] == b'\n' {
            return Some(i);
        }
        i += 1;
    }
    None
}

fn handle(config: &Config, stream: &mut TcpStream) {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(10)));
    let mut buf: Vec<u8> = Vec::new();
    let mut chunk = [0u8; 2048];
    let head_end = loop {
        match stream.read(&mut chunk) {
            Ok(0) => return,
            Ok(n) => buf.extend_from_slice(&chunk[..n]),
            Err(_) => return,
        }
        if let Some(e) = find_end(&buf) {
            break e;
        }
        if buf.len() > 16 * 1024 {
            return;
        }
    };
    let head = &buf[..head_end];
    // Request line: METHOD SP PATH SP VERSION
    let mut line_end = head.len();
    for (i, &c) in head.iter().enumerate() {
        if c == b'\r' {
            line_end = i;
            break;
        }
    }
    let words: Vec<&[u8]> = head[..line_end].split(|&c| c == b' ').collect();
    let (response, is_head) = if words.len() != 3 {
        (text("400 Bad Request", "bad request"), false)
    } else if words[0] != b"GET" && words[0] != b"HEAD" {
        (text("405 Method Not Allowed", "only GET and HEAD"), false)
    } else if words[1].is_empty() || words[1][0] != b'/' {
        (text("400 Bad Request", "bad path"), false)
    } else {
        (route(config, words[1]), words[0] == b"HEAD")
    };

    let ok = response.status == "200 OK";
    let tag = if ok { etag(&response.body) } else { Vec::new() };
    let not_modified = ok
        && match header(head, b"if-none-match") {
            Some(v) => matches(v, &tag),
            None => false,
        };
    let status = if not_modified { "304 Not Modified" } else { response.status };
    let mut out: Vec<u8> = Vec::new();
    json::raw(&mut out, "HTTP/1.1 ");
    json::raw(&mut out, status);
    json::raw(&mut out, "\r\nContent-Type: ");
    json::raw(&mut out, response.content_type);
    if !not_modified {
        json::raw(&mut out, "\r\nContent-Length: ");
        json::int(&mut out, response.body.len() as i64);
    }
    if ok {
        json::raw(&mut out, "\r\nETag: ");
        out.extend_from_slice(&tag);
    }
    json::raw(&mut out, "\r\nCache-Control: ");
    json::raw(&mut out, response.cache);
    json::raw(&mut out, "\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n");
    if !is_head && !not_modified {
        out.extend_from_slice(&response.body);
    }
    let _ = stream.write_all(&out);
    let _ = stream.flush();
    if words.len() == 3 {
        if let Ok(p) = String::from_utf8(words[1].to_vec()) {
            eprintln!("{} {} {}", status, p, if not_modified { 0 } else { response.body.len() });
        }
    }
}

fn main() {
    let config = Config {
        jm_data: PathBuf::from(setting("JM_DATA", "./journeymap/data")),
        coords_file: PathBuf::from(setting("COORDS_FILE", "./minecraft-coordinates.md")),
        cache_dir: PathBuf::from(setting("CACHE_DIR", format!("{}/.cache/jm-map", setting("HOME", ".")).as_str())),
    };
    let port = setting("PORT", "8095");
    let address = format!("127.0.0.1:{}", port);
    let listener = match TcpListener::bind(address.as_str()) {
        Ok(l) => l,
        Err(_) => {
            eprintln!("jm-map: can't listen on {}", address);
            std::process::exit(1);
        }
    };
    eprintln!("jm-map: listening on http://{}", address);
    for stream in listener.incoming() {
        if let Ok(mut stream) = stream {
            handle(&config, &mut stream);
        }
    }
}
