// The thumbnail pyramid. Level 0 is JourneyMap's own tiles. A tile at level L covers the 2×2 tiles
// of level L - 1 below it, shrunk to the same 512×512, so one level-L tile spans 2^L regions.
//
// Thumbnails are made when first asked for and kept in the cache folder. One is made again when
// any tile below it is newer, so the map catches up as JourneyMap saves more.

use std::fs;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

use crate::journeymap;
use crate::png;

const SIDE: usize = 512;

fn tile_file(dir: &Path, x: i64, z: i64) -> PathBuf {
    dir.join(format!("{},{}.png", x, z).as_str())
}

fn level_dir(cache: &Path, level: u32) -> PathBuf {
    cache.join(format!("{}", level).as_str())
}

// Milliseconds since 1970 that the file was last changed, if it exists.
fn changed(path: &Path) -> Option<u64> {
    let meta = fs::metadata(path).ok()?;
    let since = meta.modified().ok()?.duration_since(UNIX_EPOCH).ok()?;
    Some(since.as_millis() as u64)
}

// The source folder's tiles, read once a request, so the pyramid visits only the quarters that
// have tiles below them rather than asking the file system about each of 4^level places.
fn source_tiles(source: &Path) -> Vec<(i64, i64)> {
    let mut out = Vec::new();
    if let Ok(entries) = fs::read_dir(source) {
        for entry in entries {
            if let Ok(entry) = entry {
                if let Some(name) = journeymap::name_of(&entry.path()) {
                    if let Some(t) = journeymap::tile_name(name.as_str()) {
                        out.push(t);
                    }
                }
            }
        }
    }
    out
}

// Whether a source tile lies under the level-`level` tile at x, z. Shifting right rounds down,
// also for negative coordinates.
fn any_below(tiles: &[(i64, i64)], level: u32, x: i64, z: i64) -> bool {
    for &(tx, tz) in tiles {
        if tx >> level == x && tz >> level == z {
            return true;
        }
    }
    false
}

// Makes sure the tile exists and is current, and gives its file and when it changed.
fn ensure(source: &Path, tiles: &[(i64, i64)], cache: &Path, level: u32, x: i64, z: i64) -> Option<(PathBuf, u64)> {
    if !any_below(tiles, level, x, z) {
        return None;
    }
    if level == 0 {
        let path = tile_file(source, x, z);
        let when = changed(&path)?;
        return Some((path, when));
    }
    let mut below: [Option<(PathBuf, u64)>; 4] = [None, None, None, None];
    let mut newest: Option<u64> = None;
    let mut q = 0;
    while q < 4 {
        let cx = x * 2 + (q % 2) as i64;
        let cz = z * 2 + (q / 2) as i64;
        if let Some((path, when)) = ensure(source, tiles, cache, level - 1, cx, cz) {
            newest = Some(match newest {
                Some(n) if n >= when => n,
                _ => when,
            });
            below[q] = Some((path, when));
        }
        q += 1;
    }
    let newest = newest?;
    let dir = level_dir(cache, level);
    let path = tile_file(&dir, x, z);
    if let Some(when) = changed(&path) {
        if when >= newest {
            return Some((path, when));
        }
    }

    let mut quads: [Option<png::Image>; 4] = [None, None, None, None];
    let mut q = 0;
    while q < 4 {
        if let Some((child, _)) = &below[q] {
            if let Ok(bytes) = fs::read(child) {
                quads[q] = png::decode(&bytes);
            }
        }
        q += 1;
    }
    let image = png::shrink(SIDE, &quads);
    let bytes = png::encode(&image);
    fs::create_dir_all(&dir).ok()?;
    // Write a temporary file and rename it, so a reader never sees half a tile.
    let temporary = dir.join(format!("{},{}.png.part", x, z).as_str());
    fs::write(&temporary, &bytes).ok()?;
    fs::rename(&temporary, &path).ok()?;
    let when = changed(&path)?;
    Some((path, when))
}

pub fn get(source: &Path, cache: &Path, level: u32, x: i64, z: i64) -> Option<Vec<u8>> {
    let tiles = source_tiles(source);
    let (path, _) = ensure(source, &tiles, cache, level, x, z)?;
    fs::read(&path).ok()
}
