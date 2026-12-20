// The thumbnail pyramid. Level 0 is JourneyMap's own tiles. A tile at level L covers the 2×2 tiles
// of level L - 1 below it, shrunk to the same 512×512, so one level-L tile spans 2^L regions.
//
// Thumbnails are made when first asked for and kept in the cache folder. One is made again when
// any tile below it is newer, so the map catches up as JourneyMap saves more.

use std::fs;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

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

// Makes sure the tile exists and is current, and gives its file and when it changed.
fn ensure(source: &Path, cache: &Path, level: u32, x: i64, z: i64) -> Option<(PathBuf, u64)> {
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
        if let Some((path, when)) = ensure(source, cache, level - 1, cx, cz) {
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
    let (path, _) = ensure(source, cache, level, x, z)?;
    fs::read(&path).ok()
}
