// Reads JourneyMap's saved data: its map tiles and its waypoints.
//
// JourneyMap keeps one folder per world under `journeymap/data/{mp,sp}/<world>/`. Inside, each
// dimension and layer (day, night, topo, biome, cave slices) is a folder of 512×512 PNG tiles named
// `<regionX>,<regionZ>.png`, where one pixel is one block. The layout differs between JourneyMap
// versions, so this finds tile folders by what they hold rather than by name.

use std::fs;
use std::path::{Path, PathBuf};

use crate::json;
use crate::json::Value;
use crate::nbt;

pub struct Layer {
    // Folder names from the data root down to the tile folder, e.g. ["mp", "My Realm", "overworld", "day"].
    pub path: Vec<String>,
    pub tiles: Vec<(i64, i64)>,
}

pub struct Waypoint {
    pub world: String,
    pub name: String,
    pub x: i64,
    pub y: i64,
    pub z: i64,
    pub dims: Vec<String>,
    pub color: i64,
}

pub fn name_of(path: &Path) -> Option<String> {
    let name = path.file_name()?;
    let s = name.to_str()?;
    Some(String::from(s))
}

fn children(dir: &Path) -> Vec<(PathBuf, String, bool)> {
    let mut out = Vec::new();
    let entries = match fs::read_dir(dir) {
        Ok(e) => e,
        Err(_) => return out,
    };
    for entry in entries {
        let entry = match entry {
            Ok(e) => e,
            Err(_) => continue,
        };
        let path = entry.path();
        let name = match name_of(&path) {
            Some(n) => n,
            None => continue,
        };
        let is_dir = match entry.file_type() {
            Ok(t) => t.is_dir(),
            Err(_) => false,
        };
        out.push((path, name, is_dir));
    }
    out
}

fn parse_int(s: &[u8]) -> Option<i64> {
    if s.is_empty() || s.len() > 9 {
        return None;
    }
    let (negative, digits) = if s[0] == b'-' { (true, &s[1..]) } else { (false, s) };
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

// "3,-7.png" gives (3, -7).
pub fn tile_name(name: &str) -> Option<(i64, i64)> {
    let b = name.as_bytes();
    if b.len() < 7 || &b[b.len() - 4..] != b".png" {
        return None;
    }
    let stem = &b[..b.len() - 4];
    let mut comma = None;
    for (i, &c) in stem.iter().enumerate() {
        if c == b',' {
            if comma.is_some() {
                return None;
            }
            comma = Some(i);
        }
    }
    let at = comma?;
    Some((parse_int(&stem[..at])?, parse_int(&stem[at + 1..])?))
}

pub fn layers(root: &Path) -> Vec<Layer> {
    let mut out = Vec::new();
    let mut path = Vec::new();
    walk_tiles(root, &mut path, &mut out);
    out
}

fn walk_tiles(dir: &Path, path: &mut Vec<String>, out: &mut Vec<Layer>) {
    if path.len() > 6 {
        return;
    }
    let mut tiles = Vec::new();
    for (child, name, is_dir) in children(dir) {
        if is_dir {
            if name.as_str() == "waypoints" || name.starts_with(".") {
                continue;
            }
            path.push(name);
            walk_tiles(&child, path, out);
            path.pop();
        } else if let Some(t) = tile_name(name.as_str()) {
            tiles.push(t);
        }
    }
    if !tiles.is_empty() {
        out.push(Layer { path: path.clone(), tiles });
    }
}

pub fn waypoints(root: &Path) -> Vec<Waypoint> {
    let mut out = Vec::new();
    // root/<mp|sp>/<world>/...
    for (kind_dir, kind, kind_is_dir) in children(root) {
        if !kind_is_dir {
            continue;
        }
        for (world_dir, world, world_is_dir) in children(&kind_dir) {
            if !world_is_dir {
                continue;
            }
            let label = format!("{}/{}", kind, world);
            walk_waypoints(&world_dir, &label, 0, false, &mut out);
        }
    }
    out
}

fn walk_waypoints(dir: &Path, world: &str, depth: usize, inside: bool, out: &mut Vec<Waypoint>) {
    if depth > 3 {
        return;
    }
    for (child, name, is_dir) in children(dir) {
        if is_dir {
            // JourneyMap keeps dated copies under waypoints/backup/, which would show up twice.
            if name.as_str() == "backup" || name.starts_with(".") {
                continue;
            }
            let here = inside || name.as_str() == "waypoints";
            walk_waypoints(&child, world, depth + 1, here, out);
            continue;
        }
        // JourneyMap 6 saves NBT (WaypointData.dat); older versions saved a JSON file a waypoint.
        let is_json = name.ends_with(".json") && (inside || name.contains("aypoint"));
        let is_nbt = name.ends_with(".dat") && inside;
        if !is_json && !is_nbt {
            continue;
        }
        if let Ok(bytes) = fs::read(&child) {
            if bytes.len() < 16 * 1024 * 1024 {
                let value = if is_nbt { nbt::parse(&bytes) } else { json::parse(&bytes) };
                if let Some(v) = value {
                    collect(&v, world, out, 0);
                }
            }
        }
    }
}

fn strings(v: Option<&Value>) -> Vec<String> {
    let mut out = Vec::new();
    match v {
        Some(Value::Str(s)) => out.push(s.clone()),
        Some(Value::Arr(items)) => {
            for item in items.iter() {
                if let Value::Str(s) = item {
                    out.push(s.clone());
                }
            }
        }
        _ => {}
    }
    out
}

// Finds every object that looks like a waypoint: a name and an x and z, either on the object
// itself or in a `pos`/`position` object inside it.
fn collect(v: &Value, world: &str, out: &mut Vec<Waypoint>, depth: usize) {
    if depth > 16 {
        return;
    }
    match v {
        Value::Arr(items) => {
            for item in items.iter() {
                collect(item, world, out, depth + 1);
            }
        }
        Value::Obj(fields) => {
            let pos = match v.get("pos") {
                Some(p) => Some(p),
                None => v.get("position"),
            };
            let at = match pos {
                Some(p) if p.get("x").is_some() => p,
                _ => v,
            };
            let name = v.get("name").and_then(|n| n.text());
            let x = at.get("x").and_then(|n| n.num());
            let z = at.get("z").and_then(|n| n.num());
            if let (Some(name), Some(x), Some(z)) = (name, x, z) {
                // A waypoint switched off in the game stays off the map too.
                let enabled = match v.get("settings").and_then(|s| s.get("enable")) {
                    Some(Value::Num(0)) | Some(Value::Bool(false)) => false,
                    _ => match v.get("enable") {
                        Some(Value::Num(0)) | Some(Value::Bool(false)) => false,
                        _ => true,
                    },
                };
                if !enabled {
                    return;
                }
                let y = at.get("y").and_then(|n| n.num()).unwrap_or(64);
                let mut dims = strings(v.get("dimensions"));
                if dims.is_empty() {
                    dims = strings(v.get("dimension"));
                }
                if dims.is_empty() {
                    dims = strings(v.get("primaryDimension"));
                }
                let color = match v.get("color").and_then(|c| c.num()) {
                    Some(c) => c,
                    None => {
                        let r = v.get("r").and_then(|c| c.num()).unwrap_or(255);
                        let g = v.get("g").and_then(|c| c.num()).unwrap_or(255);
                        let b = v.get("b").and_then(|c| c.num()).unwrap_or(255);
                        (r & 255) * 65536 + (g & 255) * 256 + (b & 255)
                    }
                };
                out.push(Waypoint {
                    world: String::from(world),
                    name: String::from(name),
                    x,
                    y,
                    z,
                    dims,
                    color: color & 0xFFFFFF,
                });
                return;
            }
            for (_, child) in fields.iter() {
                collect(child, world, out, depth + 1);
            }
        }
        _ => {}
    }
}

pub fn layers_json(layers: &[Layer]) -> Vec<u8> {
    let mut out = Vec::new();
    out.push(b'[');
    for (i, layer) in layers.iter().enumerate() {
        if i > 0 {
            out.push(b',');
        }
        json::raw(&mut out, "{\"path\":[");
        for (j, p) in layer.path.iter().enumerate() {
            if j > 0 {
                out.push(b',');
            }
            json::quote(&mut out, p.as_str());
        }
        json::raw(&mut out, "],\"tiles\":[");
        for (j, &(x, z)) in layer.tiles.iter().enumerate() {
            if j > 0 {
                out.push(b',');
            }
            out.push(b'[');
            json::int(&mut out, x);
            out.push(b',');
            json::int(&mut out, z);
            out.push(b']');
        }
        json::raw(&mut out, "]}");
    }
    out.push(b']');
    out
}

pub fn waypoints_json(points: &[Waypoint]) -> Vec<u8> {
    let mut out = Vec::new();
    out.push(b'[');
    for (i, w) in points.iter().enumerate() {
        if i > 0 {
            out.push(b',');
        }
        json::raw(&mut out, "{\"world\":");
        json::quote(&mut out, w.world.as_str());
        json::raw(&mut out, ",\"name\":");
        json::quote(&mut out, w.name.as_str());
        json::raw(&mut out, ",\"x\":");
        json::int(&mut out, w.x);
        json::raw(&mut out, ",\"y\":");
        json::int(&mut out, w.y);
        json::raw(&mut out, ",\"z\":");
        json::int(&mut out, w.z);
        json::raw(&mut out, ",\"color\":");
        json::int(&mut out, w.color);
        json::raw(&mut out, ",\"dims\":[");
        for (j, d) in w.dims.iter().enumerate() {
            if j > 0 {
                out.push(b',');
            }
            json::quote(&mut out, d.as_str());
        }
        json::raw(&mut out, "]}");
    }
    out.push(b']');
    out
}
