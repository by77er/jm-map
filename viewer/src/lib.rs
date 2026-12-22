//! The jm-map viewer. The map's tiles, and the server's thumbnails of them, are drawn with WebGL2.
//! Pins, labels and the region and chunk grid go on a 2D canvas laid over it, and the panels around
//! the map are plain HTML that this code fills in.
//!
//! Blocks map to the screen as  screen = (block - center) * scale + size / 2,  where `scale` is
//! device pixels per block. At each zoom the viewer picks the thumbnail level whose tiles are
//! closest to one texel a pixel, and while a tile loads it draws the part of a coarser tile that
//! covers the same ground.

use std::cell::{Cell, RefCell};
use std::collections::{HashMap, HashSet};
use std::f64::consts::TAU;
use std::rc::Rc;

use serde::Deserialize;
use wasm_bindgen::prelude::*;
use wasm_bindgen::JsCast;
use wasm_bindgen_futures::JsFuture;
use web_sys::{
    AddEventListenerOptions, CanvasRenderingContext2d, Document, Element, HtmlCanvasElement, HtmlElement,
    HtmlImageElement, HtmlInputElement, HtmlOptionElement, HtmlSelectElement, KeyboardEvent, Path2d, PointerEvent,
    Response, WebGl2RenderingContext as GL, WebGlProgram, WebGlTexture, WebGlUniformLocation, WheelEvent,
};

const TILE: f64 = 512.0;
const MAX_LEVEL: u32 = 6;
// Biome cells along a region's side; each is 4×4 blocks, as in the game.
const CELLS: usize = 128;
const MIN_SCALE: f64 = 1.0 / 128.0;
const MAX_SCALE: f64 = 32.0;
// About 270 MB of pictures. The ones on screen always stay, however many they are.
const MAX_TEXTURES: usize = 192;
const MAX_LOADING: usize = 12;
// How many levels up the quick, coarse picture is that stands in while tiles load.
const THUMB_UP: u32 = 2;
// How many tiles a side a block manifest covers (src/map.rt).
const BLOCK: i64 = 32;
// How long the map has to hold still before the address and the biome list follow it.
const SETTLE_MS: f64 = 150.0;
const FADE_MS: f64 = 300.0;
// How long a player's marker takes to fade in or out.
const PLAYER_FADE_MS: f64 = 600.0;
// Faster than this, in blocks a second, a player didn't walk, ride or fly there: the marker jumps.
const JUMP_SPEED: f64 = 60.0;
// The longest a move takes: a bit more than the mod waits between two places while one moves.
const MOVE_MS: f64 = 3500.0;
const PLAYER_COLOR: &str = "#4ad3ff";
const FLY_MS: f64 = 650.0;
// How many patches a biome search lists at a time.
const PATCHES: usize = 20;
// How long the pointer rests on a listed patch before its shape is worked out, so running down the
// list doesn't start on every one.
const REST_MS: f64 = 60.0;
const LIGHT_MS: f64 = 140.0;
// How many cells to look at in one frame while working out a patch's shape.
const STEPS: usize = 120_000;
const MAX_SHAPES: usize = 32;
// How many regions a map may have for its first view to fit the land in them, not the whole of them.
const FEW: usize = 9;
// How far (CSS pixels) a press may move and still count as a click.
const CLICK_SLOP: f64 = 6.0;
// The edge of a pin, and of one from the dimension laid over the map: a portal's purple.
const EDGE: &str = "rgba(255,255,255,0.95)";
const OVER_EDGE: &str = "#a64dff";
// The colour of a pinned biome patch.
const BIOME_COLOR: &str = "#6fcf74";

#[derive(Deserialize)]
struct LayerJson {
    #[serde(flatten)]
    head: LayerHead,
    // A small layer lists its tiles; any other says how many, and the least box around them. Which
    // tiles there are, and their versions, come in block manifests.
    #[serde(default)]
    tiles: Vec<(i64, i64)>,
    #[serde(default)]
    count: usize,
    #[serde(default, rename = "box")]
    bbox: Option<(i64, i64, i64, i64)>,
}

// A block manifest: the tiles at one level in BLOCK × BLOCK of them, with their versions.
#[derive(Deserialize)]
struct BlockJson {
    tiles: Vec<(i64, i64, String)>,
}

// Where the page loads tiles from: "" for here, or the CDN's address.
#[derive(Deserialize, Default)]
struct ConfigJson {
    #[serde(default)]
    tiles: String,
}

// Which layer it is, in the server's own terms (src/model.rt).
#[derive(Deserialize)]
struct LayerHead {
    path: Vec<String>,
    server: String,
    dimension: DimensionJson,
    view: ViewJson,
}

#[derive(Deserialize)]
struct DimensionJson {
    id: String,
    path: Vec<String>,
}

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "lowercase")]
enum ViewJson {
    Day,
    Night,
    Topo,
    Biome,
    Caves { from: i64, to: i64 },
}

// The patches of each biome on a dimension's surface or in one slice of its caves, from the server's
// /api/biomes: the folders of the dimension or of the cave map, and for each patch the biome's id, a
// block in its middle, and its size in 4×4-block cells.
#[derive(Deserialize)]
struct BiomesJson {
    path: Vec<String>,
    areas: Vec<(String, i64, i64, i64)>,
}

// A region's biomes, from /biomes/<folders…>/<x>,<z>.json: runs of (index into names, count).
#[derive(Deserialize)]
struct RegionJson {
    names: Vec<String>,
    runs: Vec<usize>,
}

// A region's biomes unpacked: the biomes' ids, and an index into them for each cell.
struct Cells {
    ids: Vec<String>,
    cells: Vec<u8>,
}

impl Cells {
    fn new(json: RegionJson) -> Cells {
        let mut cells = Vec::with_capacity(CELLS * CELLS);
        for run in json.runs.chunks_exact(2) {
            let room = CELLS * CELLS - cells.len();
            cells.extend(std::iter::repeat(run[0] as u8).take(run[1].min(room)));
        }
        Cells { ids: json.names, cells }
    }

    // The part of the region that has been explored, in blocks: west, north, east and south.
    fn explored(&self) -> Option<(i64, i64, i64, i64)> {
        let mut out: Option<(i64, i64, i64, i64)> = None;
        for (i, _) in self.cells.iter().enumerate().filter(|c| *c.1 != 0) {
            let (x, z) = ((i % CELLS) as i64 * 4, (i / CELLS) as i64 * 4);
            let (a, b, c, d) = out.unwrap_or((x, z, x, z));
            out = Some((a.min(x), b.min(z), c.max(x + 4), d.max(z + 4)));
        }
        out
    }
}

enum Region {
    Loading,
    Missing,
    Known(Cells),
}

// A biome patch, by the URL folders its biomes are in and a block in it.
type PatchKey = (String, i64, i64);

// A listed patch: which of App::biomes it is in, and its place there.
type PatchAt = (usize, usize);

// In a patch being worked out: a cell of another biome, one that may belong, and one that does.
const OTHER: u8 = 0;
const SAME: u8 = 1;
const INSIDE: u8 = 2;

// A patch being worked out, by spreading from one cell to those beside it of the same biome.
struct Spread {
    key: PatchKey,
    id: String,
    // The regions reached so far, and where each is in the list; None if it has no biomes.
    masks: Vec<(i64, i64, Vec<u8>)>,
    reached: HashMap<(i64, i64), Option<usize>>,
    // Cells to look at, as (region x, region z, place in it), and those whose region is loading.
    next: Vec<(i64, i64, usize)>,
    waiting: Vec<(i64, i64, usize)>,
}

// The shape of a biome patch, in blocks.
struct Shape {
    // Its outline, from the origin so that far coordinates keep their precision.
    path: Path2d,
    origin: (i64, i64),
    // Its west, north, east and south edges.
    bounds: (i64, i64, i64, i64),
    // What it covers, as (z, west, east) for each row of cells.
    rows: Vec<(i64, i64, i64)>,
}

// The cells beside a cell, to its north, east, south and west: (region x, region z, place in it).
fn beside(x: i64, z: i64, at: usize) -> [(i64, i64, usize); 4] {
    let (column, row, last) = (at % CELLS, at / CELLS, CELLS - 1);
    [
        if row == 0 { (x, z - 1, at + last * CELLS) } else { (x, z, at - CELLS) },
        if column == last { (x + 1, z, at - last) } else { (x, z, at + 1) },
        if row == last { (x, z + 1, at - last * CELLS) } else { (x, z, at + CELLS) },
        if column == 0 { (x - 1, z, at + last) } else { (x, z, at - 1) },
    ]
}

impl Spread {
    fn new(key: PatchKey) -> Spread {
        let (x, z) = (key.1, key.2);
        let at = z.rem_euclid(512) as usize / 4 * CELLS + x.rem_euclid(512) as usize / 4;
        Spread {
            key,
            id: String::new(),
            masks: Vec::new(),
            reached: HashMap::new(),
            next: vec![(x.div_euclid(512), z.div_euclid(512), at)],
            waiting: Vec::new(),
        }
    }

    fn inside(&self, x: i64, z: i64, at: usize) -> bool {
        matches!(self.reached.get(&(x, z)), Some(&Some(i)) if self.masks[i].2[at] == INSIDE)
    }

    // The shape, once the spreading is over; None if there turned out to be nothing there.
    fn shape(&self) -> Option<Shape> {
        let side = CELLS as i64;
        let mut rows = Vec::new();
        // The sides on the patch's edge, clockwise round it: from each corner, a bit for each way
        // one goes on (0 east, 1 south, 2 west, 3 north).
        let mut sides: HashMap<(i64, i64), u8> = HashMap::new();
        for (rx, rz, mask) in &self.masks {
            for (at, _) in mask.iter().enumerate().filter(|(_, &m)| m == INSIDE) {
                let (x, z) = (rx * side + (at % CELLS) as i64, rz * side + (at / CELLS) as i64);
                match rows.last_mut() {
                    Some((row, _, east)) if *row == z * 4 && *east == x * 4 => *east += 4,
                    _ => rows.push((z * 4, x * 4, x * 4 + 4)),
                }
                let corners = [(x, z), (x + 1, z), (x + 1, z + 1), (x, z + 1)];
                for (way, (nx, nz, n)) in beside(*rx, *rz, at).into_iter().enumerate() {
                    if !self.inside(nx, nz, n) {
                        *sides.entry(corners[way]).or_insert(0) |= 1 << way;
                    }
                }
            }
        }
        let bounds = rows.iter().fold((i64::MAX, i64::MAX, i64::MIN, i64::MIN), |b, &(z, x0, x1)| {
            (b.0.min(x0), b.1.min(z), b.2.max(x1), b.3.max(z + 4))
        });
        if rows.is_empty() {
            return None;
        }
        let path = Path2d::new().ok()?;
        let origin = (bounds.0, bounds.1);
        let point = |(x, z): (i64, i64)| ((x * 4 - origin.0) as f64, (z * 4 - origin.1) as f64);
        let starts: Vec<(i64, i64)> = sides.keys().copied().collect();
        for start in starts {
            let mut at = start;
            let mut going: Option<usize> = None;
            // Follow the sides until none goes on, which is back at the start.
            while let Some(ways) = sides.get_mut(&at).filter(|w| **w != 0) {
                // Where two cells touch at a corner only, turning right stays on the same cell.
                let first = going.map(|g| g + 1).unwrap_or(0);
                let way = [first, first + 3, first + 2, first + 1].map(|w| w % 4).into_iter().find(|w| *ways & (1 << w) != 0).unwrap_or(0);
                *ways &= !(1 << way);
                if going != Some(way) {
                    let (x, z) = point(at);
                    if going.is_none() { path.move_to(x, z) } else { path.line_to(x, z) }
                }
                going = Some(way);
                let (dx, dz) = [(1, 0), (0, 1), (-1, 0), (0, -1)][way];
                at = (at.0 + dx, at.1 + dz);
            }
            if going.is_some() {
                path.close_path();
            }
        }
        Some(Shape { path, origin, bounds, rows })
    }
}

// Which listed patch is pointed at. The list's events set these without touching the App, as some
// come while it is busy filling the list; the next frame takes them up.
#[derive(Default)]
struct Pointed {
    over: Cell<Option<(usize, i64, i64)>>,
    focused: Cell<Option<(usize, i64, i64)>>,
    // Set by a click, which moves the list under the pointer, until the pointer moves again.
    held: Cell<bool>,
}

// A tile that was drawn again, or taken away, from the server's /api/events stream.
#[derive(Deserialize)]
struct TileEvent {
    #[serde(flatten)]
    layer: LayerHead,
    x: i64,
    z: i64,
    // The versions of the tile and of the thumbnails over it, level 0 up; "" where there is nothing.
    #[serde(default)]
    vs: Vec<String>,
    #[serde(default)]
    gone: bool,
}

// Where a player is, from the live stream; or that their marker is gone.
#[derive(Deserialize)]
struct PlayerEvent {
    id: String,
    #[serde(default)]
    dimension: String,
    #[serde(default)]
    x: f64,
    #[serde(default)]
    z: f64,
    #[serde(default)]
    yaw: f64,
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    gone: bool,
}

// A player's marker, moving from where it was to where it was last said to be.
struct Player {
    name: Option<String>,
    dim: Dim,
    // x, z and heading in degrees, at the start and the end of the move.
    from: [f64; 3],
    to: [f64; 3],
    start: f64,
    // How long the move takes: about as long as it was since the one before.
    dur: f64,
    born: f64,
    gone_at: Option<f64>,
}

impl Player {
    fn at(&self, t: f64) -> [f64; 3] {
        let k = if self.dur > 0.0 { ((t - self.start) / self.dur).clamp(0.0, 1.0) } else { 1.0 };
        [0, 1, 2].map(|i| self.from[i] + (self.to[i] - self.from[i]) * k)
    }

    // How solid it is: it fades in when it comes, and out when it goes.
    fn alpha(&self, t: f64) -> f64 {
        let in_ = ((t - self.born) / PLAYER_FADE_MS).clamp(0.0, 1.0);
        let out = self.gone_at.map(|g| 1.0 - ((t - g) / PLAYER_FADE_MS).clamp(0.0, 1.0)).unwrap_or(1.0);
        in_.min(out)
    }

    fn still(&self, t: f64) -> bool {
        t >= self.start + self.dur && t >= self.born + PLAYER_FADE_MS && self.gone_at.is_none()
    }
}

// A waypoint, as /api/waypoints and the live stream give it.
#[derive(Deserialize, Clone)]
struct Waypoint {
    id: String,
    name: String,
    color: String,
    dimension: String,
    x: i64,
    y: Option<i64>,
    z: i64,
}

fn dim_id(dim: Dim) -> &'static str {
    match dim {
        Dim::Overworld => "minecraft:overworld",
        Dim::Nether => "minecraft:the_nether",
        _ => "minecraft:the_end",
    }
}

// A waypoint's pin: a diamond in its colour.
fn draw_waypoint(ctx: &CanvasRenderingContext2d, sx: f64, sy: f64, color: &str, edge: &str, d: f64, big: bool) {
    let r = 9.0 * d * if big { 1.2 } else { 1.0 };
    ctx.begin_path();
    ctx.move_to(sx, sy - r);
    ctx.line_to(sx + r, sy);
    ctx.line_to(sx, sy + r);
    ctx.line_to(sx - r, sy);
    ctx.close_path();
    shadow(ctx, true, d);
    ctx.set_fill_style_str(color);
    ctx.fill();
    shadow(ctx, false, d);
    ctx.set_line_width(2.0 * d);
    ctx.set_stroke_style_str(edge);
    ctx.stroke();
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
enum Dim {
    Overworld,
    Nether,
    End,
}

fn dimension_of(id: &str) -> Dim {
    match id {
        "minecraft:the_nether" => Dim::Nether,
        "minecraft:the_end" => Dim::End,
        _ => Dim::Overworld,
    }
}

impl Dim {
    fn name(self) -> &'static str {
        match self {
            Dim::Overworld => "Overworld",
            Dim::Nether => "Nether",
            Dim::End => "The End",
        }
    }
}

// What a layer shows: the surface by day or night, a topographic map, a biome map, or the caves in
// one slice of height.
#[derive(Clone, Copy, PartialEq)]
enum View {
    Day,
    Night,
    Topo,
    Biome,
    // The slice's lowest and highest Y.
    Slice(i64, i64),
}

impl View {
    fn of(json: &ViewJson) -> View {
        match *json {
            ViewJson::Day => View::Day,
            ViewJson::Night => View::Night,
            ViewJson::Topo => View::Topo,
            ViewJson::Biome => View::Biome,
            ViewJson::Caves { from, to } => View::Slice(from, to),
        }
    }

    // The map type that the type buttons offer: day and night are one, and so are all the slices.
    fn style(self) -> &'static str {
        match self {
            View::Day | View::Night => "Surface",
            View::Topo => "Topo",
            View::Biome => "Biomes",
            View::Slice(..) => "Caves",
        }
    }
}

fn slice_text((from, to): (i64, i64)) -> String {
    format!("Y {} to {}", from, to)
}

// What the view is called beside its dimension's name.
fn view_text(json: &ViewJson) -> String {
    match json {
        ViewJson::Day => "Day".into(),
        ViewJson::Night => "Night".into(),
        ViewJson::Topo => "Topography".into(),
        ViewJson::Biome => "Biomes".into(),
        ViewJson::Caves { from, to } => format!("Caves · {}", slice_text((*from, *to))),
    }
}

// An id such as "minecraft:the_nether" or "snowy_taiga", for people.
fn pretty(segment: &str) -> String {
    let s = segment.to_lowercase();
    let s = s.strip_prefix("minecraft:").unwrap_or(&s).to_string();
    match s.as_str() {
        "overworld" => "Overworld".into(),
        "the_nether" | "nether" | "dim-1" => "Nether".into(),
        "the_end" | "end" | "dim1" => "The End".into(),
        _ => {
            let words: Vec<String> = segment
                .split(['_', '-'])
                .filter(|w| !w.is_empty())
                .map(|w| {
                    let mut c = w.chars();
                    match c.next() {
                        Some(f) => f.to_uppercase().collect::<String>() + c.as_str(),
                        None => String::new(),
                    }
                })
                .collect();
            words.join(" ")
        }
    }
}

// "minecraft:old_growth_birch_forest" gives "Old Growth Birch Forest".
fn biome_name(id: &str) -> String {
    pretty(id.rsplit(':').next().unwrap_or(id))
}

// Folders as a URL.
fn url_of(path: &[String]) -> String {
    path.iter().map(|p| String::from(js_sys::encode_uri_component(p))).collect::<Vec<_>>().join("/")
}

// Whether a biome belongs underground. A little of one can still be open to the sky.
fn is_cave(id: &str) -> bool {
    id.ends_with("_caves") || id.ends_with(":deep_dark")
}

struct Layer {
    path: Vec<String>,
    // What the layer shows, such as "Overworld · Day".
    label: String,
    // The folders of the layer's dimension, and the same as a URL.
    dim_folders: Vec<String>,
    dim_path: String,
    // The name of the server or Realm.
    server: String,
    dim: Dim,
    view: View,
    // levels[L] holds the tiles known to exist at level L: those of the blocks that have loaded.
    levels: Vec<HashSet<(i64, i64)>>,
    // How many tiles there are, and the least box around them, in tiles at level 0.
    count: usize,
    bbox: Option<(i64, i64, i64, i64)>,
    // The block manifests asked for, by (level, bx, bz): whether each has arrived.
    blocks: HashMap<(u32, i64, i64), bool>,
    // The URL folders after /tiles/ or /thumbs/<L>/, percent-encoded.
    url_path: String,
}

impl Layer {
    fn new(json: LayerJson) -> Layer {
        let mut levels = vec![json.tiles.iter().copied().collect::<HashSet<_>>()];
        for level in 1..=MAX_LEVEL {
            let below: HashSet<(i64, i64)> = levels[level as usize - 1]
                .iter()
                .map(|&(x, z)| (x.div_euclid(2), z.div_euclid(2)))
                .collect();
            levels.push(below);
        }
        let head = json.head;
        let count = json.count.max(json.tiles.len());
        let bbox = json.bbox.or_else(|| {
            let t = &json.tiles;
            (!t.is_empty()).then(|| {
                let (xs, zs) = (t.iter().map(|p| p.0), t.iter().map(|p| p.1));
                (xs.clone().min().unwrap_or(0), zs.clone().min().unwrap_or(0), xs.max().unwrap_or(0), zs.max().unwrap_or(0))
            })
        });
        Layer {
            count,
            bbox,
            blocks: HashMap::new(),
            label: format!("{} · {}", pretty(&head.dimension.id), view_text(&head.view)),
            dim: dimension_of(&head.dimension.id),
            view: View::of(&head.view),
            server: head.server,
            levels,
            dim_path: url_of(&head.dimension.path),
            dim_folders: head.dimension.path,
            url_path: url_of(&head.path),
            path: head.path,
        }
    }

    // What a link calls this layer: its dimension and view, and the lowest Y of a cave slice.
    fn link_name(&self) -> String {
        let dim = match self.dim {
            Dim::Overworld => "overworld",
            Dim::Nether => "nether",
            Dim::End => "end",
        };
        match self.view {
            View::Day => format!("{}/day", dim),
            View::Night => format!("{}/night", dim),
            View::Topo => format!("{}/topo", dim),
            View::Biome => format!("{}/biomes", dim),
            View::Slice(from, _) => format!("{}/caves/{}", dim, from),
        }
    }

    // A tile's address carries its version, a hash of its picture, so that any cache may keep it
    // for good: a changed tile has a new address. `base` is the CDN's address, or "" for here.
    fn url(&self, base: &str, level: u32, x: i64, z: i64, version: Option<&str>) -> String {
        let name = js_sys::encode_uri_component(&format!("{},{}", x, z));
        let query = version.map(|v| format!("?v={}", v)).unwrap_or_default();
        if level == 0 {
            format!("{}/tiles/{}/{}.png{}", base, self.url_path, name, query)
        } else {
            format!("{}/thumbs/{}/{}/{}.png{}", base, level, self.url_path, name, query)
        }
    }

    fn block_url(&self, base: &str, (level, bx, bz): (u32, i64, i64)) -> String {
        let name = js_sys::encode_uri_component(&format!("{},{}", bx, bz));
        format!("{}/api/blocks/{}/{}/{}.json", base, level, self.url_path, name)
    }

    // The block manifest that tells of a tile.
    fn block_of(level: u32, x: i64, z: i64) -> (u32, i64, i64) {
        (level, x.div_euclid(BLOCK), z.div_euclid(BLOCK))
    }

    // Whether the least box around the tiles reaches the tile at `level`.
    fn in_box(&self, level: u32, x: i64, z: i64) -> bool {
        let side = 1i64 << level;
        self.bbox.is_some_and(|(x0, z0, x1, z1)| {
            (x0.div_euclid(side)..=x1.div_euclid(side)).contains(&x) && (z0.div_euclid(side)..=z1.div_euclid(side)).contains(&z)
        })
    }

    // Whether the least box around the tiles reaches into a block.
    fn box_meets(&self, (level, bx, bz): (u32, i64, i64)) -> bool {
        let side = 1i64 << level;
        self.bbox.is_some_and(|(x0, z0, x1, z1)| {
            let (x0, z0, x1, z1) = (x0.div_euclid(side), z0.div_euclid(side), x1.div_euclid(side), z1.div_euclid(side));
            bx * BLOCK <= x1 && x0 < (bx + 1) * BLOCK && bz * BLOCK <= z1 && z0 < (bz + 1) * BLOCK
        })
    }

    // Whether the block manifest that tells of a tile has arrived.
    fn known(&self, level: u32, x: i64, z: i64) -> bool {
        self.blocks.get(&Layer::block_of(level, x, z)) == Some(&true)
    }

    // Whether there is a tile, or may be one whose block manifest hasn't arrived yet.
    fn may_have(&self, level: u32, x: i64, z: i64) -> bool {
        self.levels[level as usize].contains(&(x, z)) || !self.known(level, x, z) && self.in_box(level, x, z)
    }

    // Grows the least box to take in a tile at level 0.
    fn grow(&mut self, x: i64, z: i64) {
        self.bbox = Some(match self.bbox {
            Some((x0, z0, x1, z1)) => (x0.min(x), z0.min(z), x1.max(x), z1.max(z)),
            None => (x, z, x, z),
        });
    }
}

enum TexState {
    Loading,
    Ready(WebGlTexture),
    Missing,
}

struct Tex {
    state: TexState,
    used: u64,
}

type Key = (usize, u32, i64, i64);

#[derive(Clone, Copy, PartialEq)]
enum Kind {
    // The middle of a biome patch, pinned while its popup is open.
    Biome,
    // Set by friends on the page.
    Waypoint,
}

// Something to pin on the map: a waypoint, or a patch of a biome.
#[derive(Clone)]
struct Place {
    kind: Kind,
    name: String,
    // Its coordinates in its own dimension, and where that is on the map, in the map's blocks.
    dim: Dim,
    x: i64,
    y: i64,
    z: i64,
    at: (f64, f64),
    // Whether it belongs to the dimension laid over the map.
    over: bool,
    color: String,
    // A longer description, for the popup.
    detail: String,
    sub: String,
    // A waypoint's id, for changing it.
    id: String,
    // Whether Y means anything: a biome patch and some waypoints have none.
    has_y: bool,
}

fn swatch_class(kind: Kind) -> &'static str {
    match kind {
        Kind::Waypoint => "swatch waypoint",
        Kind::Biome => "swatch",
    }
}

// The dimension before the coordinates of a place that isn't in the one the map shows.
fn place_dim(p: &Place) -> String {
    if p.over { format!("{} · ", p.dim.name()) } else { String::new() }
}

// A player's path over the range chosen on the timeline, as web/history.js gives it: the pieces
// between breaks, each place as [time, x, z] and each piece with how strongly to draw it (older is
// fainter), the marks where it broke, and where the playhead is.
#[derive(Deserialize, Default)]
struct Track {
    #[serde(default)]
    pieces: Vec<TrackPiece>,
    #[serde(default)]
    marks: Vec<TrackMark>,
    #[serde(default)]
    at: Option<TrackAt>,
    // Keep the playhead's place in view: set while the playhead is moved on the timeline.
    #[serde(default)]
    follow: bool,
}

#[derive(Deserialize)]
struct TrackPiece {
    dim: String,
    pts: Vec<[f64; 3]>,
    #[serde(default = "one")]
    a: f64,
}

fn one() -> f64 {
    1.0
}

#[derive(Deserialize)]
struct TrackMark {
    kind: String,
    dim: String,
    x: f64,
    z: f64,
    // When it happened, and what the player was about to do, such as "entering the Nether".
    #[serde(default)]
    t: Option<f64>,
    #[serde(default)]
    before: Option<String>,
    // Words beside it, such as "in the End, 20 min".
    #[serde(default)]
    label: Option<String>,
}

#[derive(Deserialize)]
struct TrackAt {
    dim: String,
    x: f64,
    z: f64,
}

// How to draw a path of one dimension on the map of another: Nether blocks are 8 Overworld ones. The
// End has no such place.
fn track_factor(here: Dim, there: Dim) -> Option<f64> {
    match (here, there) {
        (a, b) if a == b => Some(1.0),
        (Dim::Overworld, Dim::Nether) => Some(8.0),
        (Dim::Nether, Dim::Overworld) => Some(1.0 / 8.0),
        _ => None,
    }
}

// A time of day in the viewer's own time, to the minute.
fn clock_time(t: f64) -> String {
    let date = js_sys::Date::new(&JsValue::from_f64(t));
    let options = js_sys::Object::new();
    let _ = js_sys::Reflect::set(&options, &"hour".into(), &"numeric".into());
    let _ = js_sys::Reflect::set(&options, &"minute".into(), &"2-digit".into());
    date.to_locale_time_string_with_options("default", &options).into()
}

fn mark_glyph(kind: &str) -> &'static str {
    match kind {
        "end" => "\u{1F30C}",
        "died" => "\u{1F480}",
        "teleport" => "\u{1F300}",
        "offline" => "\u{1F50C}",
        "dimension" => "\u{1F7E3}",
        _ => "\u{2022}",
    }
}

// A pin as drawn this frame: where it can be clicked, and which place it is.
struct Marker {
    sx: f64,
    sy: f64,
    place: usize,
}

struct Fly {
    from: (f64, f64, f64),
    to: (f64, f64, f64),
    start: f64,
}

struct App {
    canvas: HtmlCanvasElement,
    overlay: HtmlCanvasElement,
    ctx: CanvasRenderingContext2d,
    gl: GL,
    u_rect: WebGlUniformLocation,
    u_uv: WebGlUniformLocation,
    u_alpha: WebGlUniformLocation,
    u_rock: WebGlUniformLocation,
    layers: Vec<Layer>,
    current: usize,
    fading_from: Option<(usize, f64)>,
    // Whether the dimension on the other side of the portals is drawn over this one, and how solid.
    over: bool,
    over_alpha: f64,
    // Whether the surface is shown by night, also while another view hides it.
    night: bool,
    cx: f64,
    cz: f64,
    scale: f64,
    textures: HashMap<Key, Tex>,
    // Each tile's (and thumbnail's) version, from the block manifests and the live updates.
    versions: HashMap<Key, String>,
    // The CDN's address that tiles are loaded from, until it fails once; "" for here.
    tiles_base: String,
    frame: u64,
    dirty: bool,
    // When the map was last drawn, until it has held still for a moment.
    drawn_at: Option<f64>,
    // Pointers that are down, as (id, x, y) in device pixels.
    pointers: Vec<(i32, f64, f64)>,
    // How far the current press has moved, in device pixels.
    moved: f64,
    // The last two-finger midpoint and spread.
    pinch: Option<(f64, f64, f64)>,
    fly: Option<Fly>,
    // Where a smooth zoom is heading: log2 of the scale, about a screen point.
    zoom_goal: Option<(f64, f64, f64)>,
    fit_pending: bool,
    // Whether the page is about to load again, as the map just got its first land or lost its last.
    reloading: bool,
    show_waypoints: bool,
    waypoints: Vec<Waypoint>,
    show_grid: bool,
    places: Vec<Place>,
    markers: Vec<Marker>,
    hovered: Option<usize>,
    selected: Option<usize>,
    search: String,
    biomes: Vec<BiomesJson>,
    // Which of those is the pinned patch in.
    pinned_in: usize,
    // Regions whose biomes have been asked for, by the URL folders they are in.
    cells: HashMap<(String, i64, i64), Region>,
    pointed: Rc<Pointed>,
    // The patch to light up, since when, and the work on its shape.
    wanted: Option<PatchKey>,
    wanted_since: f64,
    spread: Option<Spread>,
    // Shapes worked out so far; None for a patch that isn't there.
    shapes: HashMap<PatchKey, Option<Rc<Shape>>>,
    // The patch lit up, and how much, from 0 to 1.
    lit: Option<(PatchKey, Rc<Shape>)>,
    light: f64,
    lit_at: f64,
    // Where the pointer last was, in device pixels.
    pointer: Option<(f64, f64)>,
    biome_search: String,
    // How many patches the search lists so far; "Show more" adds to it.
    biome_limit: usize,
    // The centre the biome list was last sorted for.
    listed_at: Option<(i64, i64)>,
    last_hash: String,
    loading_shown: bool,
    // What each dimension of each server last showed, and the lowest Y of its last cave slice, so
    // that coming back finds it as it was.
    last_view: HashMap<(String, Dim), View>,
    last_slice: HashMap<(String, Dim), i64>,
    // The view left by the last switch between dimensions, and the one arrived at, to go back to
    // exactly if nothing moved in between.
    switched: Option<(Dim, [f64; 3], [f64; 3])>,
    // Players' markers, by an id that changes with each start of the server.
    players: HashMap<String, Player>,
    // Friends' faces by name, as they load; a name without one keeps a plain marker.
    faces: HashMap<String, HtmlImageElement>,
    // Whether a marker moved in the last frame, so that the frame after the move gets drawn too.
    players_moved: bool,
    // The path from the History panel, and how far along it the slider is, as a time.
    track: Track,
    track_at: f64,
    // The place on the path that the pointer is over: on screen, its time and its dimension.
    track_hover: Option<(f64, f64, f64, Dim)>,
}

fn window() -> web_sys::Window {
    web_sys::window().expect("no window")
}

fn doc() -> Document {
    window().document().expect("no document")
}

fn element<T: JsCast>(id: &str) -> T {
    doc()
        .get_element_by_id(id)
        .unwrap_or_else(|| panic!("no #{}", id))
        .dyn_into::<T>()
        .unwrap_or_else(|_| panic!("#{} has the wrong type", id))
}

// A new element with a class and text. Text goes in as text, never as HTML.
// Fills a row of buttons, one of them pressed. The row hides itself when there's nothing to choose.
fn segmented(id: &str, items: Vec<(String, bool)>) {
    let row: HtmlElement = element(id);
    let old: Vec<Element> = std::iter::successors(row.first_element_child(), |b| b.next_element_sibling()).collect();
    // The same buttons stay in place, so the one in use keeps the keyboard's focus.
    if old.len() == items.len() && old.iter().zip(&items).all(|(b, (text, _))| b.get_attribute("data-value").as_ref() == Some(text)) {
        for (b, (_, on)) in old.iter().zip(&items) {
            let _ = b.set_attribute("aria-pressed", if *on { "true" } else { "false" });
        }
        return;
    }
    row.set_inner_html("");
    for (text, on) in &items {
        let b = el("button", "", text);
        let _ = b.set_attribute("type", "button");
        let _ = b.set_attribute("data-value", text);
        let _ = b.set_attribute("aria-pressed", if *on { "true" } else { "false" });
        let _ = row.append_child(&b);
    }
    row.set_hidden(items.len() < 2);
}

// Names a switch, and dims it while it has nothing to change.
fn switch(id: &str, name: &str, on: bool, hint: &str) {
    let input: HtmlInputElement = element(id);
    input.set_disabled(!on);
    let _ = input.set_attribute("aria-label", name);
    let _ = input.set_attribute("aria-description", hint);
    element::<HtmlElement>(&format!("{}-row", id)).set_title(hint);
}

// Opens or closes one of the sliders under the switches.
fn open_slide(id: &str, open: bool) {
    let slide: Element = element(id);
    let _ = slide.set_attribute("class", if open { "slide open" } else { "slide" });
    let _ = slide.toggle_attribute_with_force("inert", !open);
}

fn el(tag: &str, class: &str, text: &str) -> Element {
    let e = doc().create_element(tag).expect("create_element");
    if !class.is_empty() {
        e.set_class_name(class);
    }
    if !text.is_empty() {
        e.set_text_content(Some(text));
    }
    e
}

fn dpr() -> f64 {
    window().device_pixel_ratio()
}

fn now() -> f64 {
    js_sys::Date::now()
}

fn ease(t: f64) -> f64 {
    if t < 0.5 { 4.0 * t * t * t } else { 1.0 - (-2.0 * t + 2.0).powi(3) / 2.0 }
}

// 12345 as "12,345".
fn grouped(n: i64) -> String {
    let digits = n.unsigned_abs().to_string();
    let mut out = String::new();
    for (i, c) in digits.chars().enumerate() {
        if i > 0 && (digits.len() - i) % 3 == 0 {
            out.push(',');
        }
        out.push(c);
    }
    if n < 0 { format!("-{}", out) } else { out }
}

// The nearest of the eight compass points to a bearing in degrees, clockwise from north.
fn compass(degrees: f64) -> &'static str {
    const POINTS: [&str; 8] = ["N", "NE", "E", "SE", "S", "SW", "W", "NW"];
    POINTS[(degrees / 45.0).round().rem_euclid(8.0) as usize % 8]
}

async fn fetch_text(url: &str) -> Option<String> {
    let response = JsFuture::from(window().fetch_with_str(url)).await.ok()?;
    let response: Response = response.dyn_into().ok()?;
    if !response.ok() {
        return None;
    }
    let text = JsFuture::from(response.text().ok()?).await.ok()?;
    text.as_string()
}

fn copy_to_clipboard(text: &str) {
    let clipboard = js_sys::Reflect::get(&window(), &"navigator".into())
        .and_then(|n| js_sys::Reflect::get(&n, &"clipboard".into()));
    if let Ok(clipboard) = clipboard {
        if let Ok(write) = js_sys::Reflect::get(&clipboard, &"writeText".into()) {
            if let Ok(write) = write.dyn_into::<js_sys::Function>() {
                let _ = write.call1(&clipboard, &JsValue::from_str(text));
            }
        }
    }
}

fn compile(gl: &GL, kind: u32, source: &str) -> Result<web_sys::WebGlShader, String> {
    let shader = gl.create_shader(kind).ok_or("no shader")?;
    gl.shader_source(&shader, source);
    gl.compile_shader(&shader);
    if gl.get_shader_parameter(&shader, GL::COMPILE_STATUS).as_bool().unwrap_or(false) {
        Ok(shader)
    } else {
        Err(gl.get_shader_info_log(&shader).unwrap_or_default())
    }
}

fn program(gl: &GL) -> Result<WebGlProgram, String> {
    let vs = compile(
        gl,
        GL::VERTEX_SHADER,
        "#version 300 es
        in vec2 a;
        uniform vec4 rect;
        uniform vec4 uv;
        out vec2 t;
        void main() {
            gl_Position = vec4(mix(rect.xy, rect.zw, a), 0.0, 1.0);
            t = mix(uv.xy, uv.zw, a);
        }",
    )?;
    let fs = compile(
        gl,
        GL::FRAGMENT_SHADER,
        "#version 300 es
        precision mediump float;
        in vec2 t;
        uniform sampler2D tile;
        uniform float alpha;
        uniform float rock;
        out vec4 color;
        void main() {
            vec4 c = texture(tile, t);
            // Cave maps paint solid rock black, which would only darken a map below.
            float seen = mix(1.0, smoothstep(0.0, 0.05, max(c.r, max(c.g, c.b))), rock);
            color = vec4(c.rgb, c.a * alpha * seen);
        }",
    )?;
    let p = gl.create_program().ok_or("no program")?;
    gl.attach_shader(&p, &vs);
    gl.attach_shader(&p, &fs);
    gl.bind_attrib_location(&p, 0, "a");
    gl.link_program(&p);
    if gl.get_program_parameter(&p, GL::LINK_STATUS).as_bool().unwrap_or(false) {
        Ok(p)
    } else {
        Err(gl.get_program_info_log(&p).unwrap_or_default())
    }
}

// Parses the address: the view, then the place in that dimension's own blocks and log2(scale),
// such as #nether/caves/96/-39,133,2.00 (a slice may be written y96 too). Older addresses are
// #x,z,log2(scale), on the Overworld's surface, or with a view after them, #x,z,s,nether/caves/96.
fn parse_hash(hash: &str) -> Option<(f64, f64, f64, Option<String>)> {
    let hash = hash.trim_start_matches('#').trim();
    // The new form starts with the view's name; the old ones with a number.
    let named = hash.chars().next().is_some_and(|c| c.is_ascii_alphabetic());
    let (view, place) = match hash.rsplit_once('/') {
        Some((view, place)) if named => (Some(view), place),
        _ => (None, hash),
    };
    let mut parts = place.split(',').map(str::trim);
    let mut number = || parts.next()?.parse::<f64>().ok().filter(|n| n.is_finite());
    let (x, z, s) = (number()?, number()?, number()?);
    let old = parts.next().filter(|v| !v.is_empty());
    let view = view.or(old).map(|v| {
        let v = v.to_lowercase();
        // nether/caves/y96 is nether/caves/96.
        match v.rsplit_once("/y") {
            Some((head, from)) if !from.is_empty() && from.chars().all(|c| c.is_ascii_digit() || c == '-') => format!("{}/{}", head, from),
            _ => v,
        }
    });
    Some((x, z, s.clamp(MIN_SCALE.log2(), MAX_SCALE.log2()), view))
}

// The layer an address opens: the one it names, or else the Overworld's surface by day. Prefers
// the given server; without a surface it's what the first dimension there is opens with.
fn opening_layer(layers: &[Layer], server: Option<&str>, view: Option<&str>) -> usize {
    let find = |fits: &dyn Fn(&Layer) -> bool| {
        layers.iter().position(|l| Some(l.server.as_str()) == server && fits(l)).or_else(|| layers.iter().position(|l| fits(l)))
    };
    // A view that is gone, such as a slice no longer kept, still names its dimension.
    let named_dim = view.and_then(|v| match v.split('/').next() {
        Some("overworld") => Some(Dim::Overworld),
        Some("nether") => Some(Dim::Nether),
        Some("end") => Some(Dim::End),
        _ => None,
    });
    view.and_then(|v| find(&|l| l.link_name() == v))
        .or_else(|| {
            let dim = named_dim?;
            let server = server.or(layers.first().map(|l| l.server.as_str()))?;
            first_view(layers, server, dim)
        })
        .or_else(|| find(&|l| l.dim == Dim::Overworld && l.view == View::Day))
        .or_else(|| {
            let server = server.or(layers.first().map(|l| l.server.as_str()))?;
            [Dim::Overworld, Dim::Nether, Dim::End].into_iter().find_map(|dim| first_view(layers, server, dim))
        })
        .unwrap_or(0)
}

// The layer a dimension opens with: the surface, or in the Nether, which has none, the caves. The
// slice is the one with most explored, the highest of equals; a biome map only if there's no other.
fn first_view(layers: &[Layer], server: &str, dim: Dim) -> Option<usize> {
    let rank = |l: &Layer| match l.view {
        View::Slice(from, _) => (if dim == Dim::Nether { 6 } else { 3 }, l.count, from),
        View::Day => (5, 0, 0),
        View::Night => (4, 0, 0),
        View::Topo => (2, 0, 0),
        View::Biome => (0, 0, 0),
    };
    (0..layers.len()).filter(|&i| layers[i].server == server && layers[i].dim == dim).max_by_key(|&i| rank(&layers[i]))
}

fn round_rect(ctx: &CanvasRenderingContext2d, x: f64, y: f64, w: f64, h: f64, r: f64) {
    ctx.begin_path();
    ctx.move_to(x + r, y);
    let _ = ctx.arc_to(x + w, y, x + w, y + h, r);
    let _ = ctx.arc_to(x + w, y + h, x, y + h, r);
    let _ = ctx.arc_to(x, y + h, x, y, r);
    let _ = ctx.arc_to(x, y, x + w, y, r);
    ctx.close_path();
}

fn shadow(ctx: &CanvasRenderingContext2d, on: bool, d: f64) {
    if on {
        ctx.set_shadow_color("rgba(0,0,0,0.45)");
        ctx.set_shadow_blur(6.0 * d);
        ctx.set_shadow_offset_y(2.0 * d);
    } else {
        ctx.set_shadow_color("rgba(0,0,0,0)");
        ctx.set_shadow_blur(0.0);
        ctx.set_shadow_offset_y(0.0);
    }
}

// A player's name above their marker.
fn name_tag(ctx: &CanvasRenderingContext2d, name: &str, x: f64, y: f64, d: f64) {
    ctx.set_font(&format!("600 {}px ui-sans-serif, system-ui, sans-serif", (12.0 * d).round()));
    ctx.set_text_baseline("middle");
    ctx.set_text_align("center");
    ctx.set_line_width(3.0 * d);
    ctx.set_stroke_style_str("rgba(16,18,25,0.85)");
    let _ = ctx.stroke_text(name, x, y);
    ctx.set_fill_style_str("#f3f5fa");
    let _ = ctx.fill_text(name, x, y);
}

// A round badge, centred on (sx, sy).
fn draw_badge(ctx: &CanvasRenderingContext2d, sx: f64, sy: f64, color: &str, edge: &str, d: f64, big: bool) {
    let r = 8.0 * d * if big { 1.2 } else { 1.0 };
    ctx.begin_path();
    let _ = ctx.arc(sx, sy, r, 0.0, TAU);
    shadow(ctx, true, d);
    ctx.set_fill_style_str(color);
    ctx.fill();
    shadow(ctx, false, d);
    ctx.set_line_width(2.0 * d);
    ctx.set_stroke_style_str(edge);
    ctx.stroke();
}

impl App {
    fn size(&self) -> (f64, f64) {
        (self.canvas.width() as f64, self.canvas.height() as f64)
    }

    fn to_screen(&self, bx: f64, bz: f64) -> (f64, f64) {
        let (w, h) = self.size();
        ((bx - self.cx) * self.scale + w / 2.0, (bz - self.cz) * self.scale + h / 2.0)
    }

    fn to_block(&self, sx: f64, sy: f64) -> (f64, f64) {
        let (w, h) = self.size();
        ((sx - w / 2.0) / self.scale + self.cx, (sy - h / 2.0) / self.scale + self.cz)
    }

    fn zoom_at(&mut self, sx: f64, sy: f64, factor: f64) {
        let (bx, bz) = self.to_block(sx, sy);
        self.scale = (self.scale * factor).clamp(MIN_SCALE, MAX_SCALE);
        let (w, h) = self.size();
        self.cx = bx - (sx - w / 2.0) / self.scale;
        self.cz = bz - (sy - h / 2.0) / self.scale;
        self.dirty = true;
    }

    // Starts, or extends, a smooth zoom by `steps` doublings about a screen point.
    fn zoom_by(&mut self, steps: f64, sx: f64, sy: f64) {
        let from = self.zoom_goal.map(|g| g.0).unwrap_or(self.scale.log2());
        let goal = (from + steps).clamp(MIN_SCALE.log2(), MAX_SCALE.log2());
        self.zoom_goal = Some((goal, sx, sy));
        self.fly = None;
        self.dirty = true;
    }

    fn fly_to(&mut self, bx: f64, bz: f64, log_scale: f64) {
        self.fly = Some(Fly {
            from: (self.cx, self.cz, self.scale.log2()),
            to: (bx, bz, log_scale.clamp(MIN_SCALE.log2(), MAX_SCALE.log2())),
            start: now(),
        });
        self.zoom_goal = None;
        self.dirty = true;
    }

    // How much of the map's left side the panels cover, in device pixels. On narrow screens they
    // sit over the map's top instead, and the map keeps its middle.
    fn left_inset(&self) -> f64 {
        // On a phone the panels are a sheet that comes and goes, so the map keeps its middle.
        let phone = window().document().and_then(|d| d.body()).is_some_and(|b| b.class_name().split_whitespace().any(|c| c == "phone"));
        if phone {
            return 0.0;
        }
        let panel: Element = element("left");
        (panel.get_bounding_client_rect().right() + 12.0) * dpr()
    }

    // The block to centre on so that (bx, bz) lands in the middle of the uncovered part.
    fn centre_for(&self, bx: f64, bz: f64, log_scale: f64) -> (f64, f64) {
        (bx - self.left_inset() / 2.0 / 2f64.powf(log_scale), bz)
    }

    // The regions whose explored part is worth knowing exactly, while the map is small: where each
    // one's biomes are.
    fn few(&self) -> Vec<(String, i64, i64)> {
        let Some(layer) = self.layers.get(self.current).filter(|l| l.count <= FEW) else { return Vec::new() };
        let Some(b) = self.biomes_of(layer) else { return Vec::new() };
        let path = url_of(&self.biomes[b].path);
        layer.levels[0].iter().map(|&(x, z)| (path.clone(), x, z)).collect()
    }

    // The centre and log2 scale that show all of the current layer.
    fn fit_view(&self) -> Option<(f64, f64, f64)> {
        // A small layer's tiles are all listed; a bigger one's, the corners of their box.
        let layer = self.layers.get(self.current)?;
        let tiles: Vec<(i64, i64)> = if layer.count <= FEW {
            layer.levels[0].iter().copied().collect()
        } else {
            let (x0, z0, x1, z1) = layer.bbox?;
            vec![(x0, z0), (x1, z1)]
        };
        if tiles.is_empty() {
            return None;
        }
        // In blocks. A small map has much less land than its regions have room for.
        let few = self.few();
        let (mut x0, mut z0, mut x1, mut z1) = (i64::MAX, i64::MAX, i64::MIN, i64::MIN);
        for &(x, z) in tiles.iter() {
            let part = few.iter().find(|k| (k.1, k.2) == (x, z)).and_then(|k| match self.cells.get(k) {
                Some(Region::Known(known)) => known.explored(),
                _ => None,
            });
            let (west, north, east, south) = part.unwrap_or((0, 0, 512, 512));
            x0 = x0.min(x * 512 + west);
            z0 = z0.min(z * 512 + north);
            x1 = x1.max(x * 512 + east);
            z1 = z1.max(z * 512 + south);
        }
        let (bw, bh) = ((x1 - x0) as f64, (z1 - z0) as f64);
        let (w, h) = self.size();
        let room = (w - self.left_inset() - 80.0 * dpr()).max(100.0);
        let closest = 3.0 * dpr();
        let scale = (room / bw).min((h - 80.0 * dpr()) / bh).clamp(MIN_SCALE, closest).log2();
        let (cx, cz) = self.centre_for(x0 as f64 + bw / 2.0, z0 as f64 + bh / 2.0, scale);
        Some((cx, cz, scale))
    }

    // The level whose texels are closest to one device pixel.
    fn level(&self) -> u32 {
        let l = (1.0 / self.scale).log2().floor();
        if l < 0.0 { 0 } else { (l as u32).min(MAX_LEVEL) }
    }

    // A tile was drawn again: fetch it and the thumbnails over it afresh. What's on screen
    // stays until the new picture has loaded, so nothing flickers.
    fn tile_changed(&mut self, me: &Rc<RefCell<App>>, event: TileEvent) {
        let known = self.layers.iter().position(|l| l.path == event.layer.path);
        if self.layers.is_empty() && !event.gone {
            // The first land there is. More of it is on its way, so give that a moment.
            self.start_over();
            return;
        }
        let index = match known {
            Some(i) => i,
            None if event.gone => return,
            None => {
                // A layer that didn't exist when the page loaded, such as the first trip to the Nether.
                self.layers.push(Layer::new(LayerJson { head: event.layer, tiles: Vec::new(), count: 0, bbox: None }));
                self.update_controls();
                self.layers.len() - 1
            }
        };
        let layer = &mut self.layers[index];
        let had = layer.levels[0].contains(&(event.x, event.z));
        if event.gone {
            layer.count = layer.count.saturating_sub(had as usize);
            if index == self.current && layer.count == 0 {
                self.start_over();
            }
        } else {
            layer.count += !had as usize;
            layer.grow(event.x, event.z);
        }
        // The event has the versions of the tile and of each thumbnail over it, "" where nothing is
        // left. What is on screen stays until the new picture has loaded.
        for level in 0..=MAX_LEVEL {
            let side = 1i64 << level;
            let key = (index, level, event.x.div_euclid(side), event.z.div_euclid(side));
            let version = event.vs.get(level as usize).cloned().unwrap_or_default();
            if version.is_empty() {
                self.layers[index].levels[level as usize].remove(&(key.2, key.3));
                self.versions.remove(&key);
                if let Some(Tex { state: TexState::Ready(old), .. }) = self.textures.remove(&key) {
                    self.gl.delete_texture(Some(&old));
                }
            } else {
                self.layers[index].levels[level as usize].insert((key.2, key.3));
                if self.versions.insert(key, version.clone()).as_ref() != Some(&version) {
                    self.reload(me, key);
                }
            }
        }
        self.dirty = true;
    }

    // Loads the page again in a few seconds.
    fn start_over(&mut self) {
        if !std::mem::replace(&mut self.reloading, true) {
            let again = Closure::once_into_js(|| {
                let _ = window().location().reload();
            });
            let _ = window().set_timeout_with_callback_and_timeout_and_arguments_0(again.unchecked_ref(), 3000);
        }
    }

    // Whether any explored land of the current layer is on screen.
    fn land_in_view(&self) -> bool {
        let Some(layer) = self.layers.get(self.current) else { return false };
        let level = self.level();
        let span = TILE * (1u64 << level) as f64;
        let (w, h) = self.size();
        let (a, b) = (self.to_block(0.0, 0.0), self.to_block(w, h));
        let at = |n: f64| (n / span).floor() as i64;
        (at(a.1)..=at(b.1)).any(|z| (at(a.0)..=at(b.0)).any(|x| layer.may_have(level, x, z)))
    }

    fn reload(&mut self, me: &Rc<RefCell<App>>, key: Key) {
        match self.textures.get(&key).map(|t| &t.state) {
            Some(TexState::Ready(_)) => {}
            // Never shown, or not there before: the next draw asks for it, with the new version.
            Some(TexState::Missing) => {
                self.textures.remove(&key);
                return;
            }
            _ => return,
        }
        let (layer, level, x, z) = key;
        let asked = self.versions.get(&key).cloned();
        let url = self.layers[layer].url(&self.tiles_base, level, x, z, asked.as_deref());
        let Ok(image) = HtmlImageElement::new() else { return };
        image.set_cross_origin(Some("anonymous"));
        let on_load = {
            let app = me.clone();
            let image = image.clone();
            Closure::once_into_js(move || {
                let mut a = app.borrow_mut();
                // A newer one was asked for since.
                if a.versions.get(&key) != asked.as_ref() {
                    return;
                }
                let Some(texture) = upload(&a.gl, &image) else { return };
                let used = a.frame;
                if let Some(Tex { state: TexState::Ready(old), .. }) =
                    a.textures.insert(key, Tex { state: TexState::Ready(texture), used })
                {
                    a.gl.delete_texture(Some(&old));
                }
                a.dirty = true;
            })
        };
        image.set_onload(Some(on_load.unchecked_ref()));
        image.set_src(&url);
    }

    // Asks for the block manifests of a layer's tiles at `level` in a range of them, inside the least
    // box around its tiles, that haven't been asked for. They come from the CDN, which checks them
    // with the map each time, or from here if it fails.
    fn want_blocks(&mut self, me: &Rc<RefCell<App>>, li: usize, level: u32, (tx0, tz0, tx1, tz1): (i64, i64, i64, i64)) {
        let (b0, b1) = (Layer::block_of(level, tx0, tz0), Layer::block_of(level, tx1, tz1));
        // A view far out can't span many; this only guards against a mistake.
        if (b1.1 - b0.1 + 1) * (b1.2 - b0.2 + 1) > 64 {
            return;
        }
        for bz in b0.2..=b1.2 {
            for bx in b0.1..=b1.1 {
                let block = (level, bx, bz);
                let layer = &self.layers[li];
                if layer.blocks.contains_key(&block) || !layer.box_meets(block) {
                    continue;
                }
                self.layers[li].blocks.insert(block, false);
                let (me, path) = (me.clone(), self.layers[li].path.clone());
                let (cdn, here) = (self.layers[li].block_url(&self.tiles_base, block), self.layers[li].block_url("", block));
                let from_cdn = !self.tiles_base.is_empty();
                wasm_bindgen_futures::spawn_local(async move {
                    let mut text = fetch_text(&cdn).await;
                    if text.is_none() && from_cdn {
                        let mut a = me.borrow_mut();
                        if !a.tiles_base.is_empty() {
                            a.tiles_base.clear();
                        }
                        drop(a);
                        text = fetch_text(&here).await;
                    }
                    let list = text.and_then(|t| serde_json::from_str::<BlockJson>(&t).ok());
                    let mut a = me.borrow_mut();
                    // The layers are the same as when it was asked for, unless the page started over.
                    let Some(li) = a.layers.iter().position(|l| l.path == path) else { return };
                    let Some(list) = list else {
                        // Asked again when next drawn.
                        a.layers[li].blocks.remove(&block);
                        return;
                    };
                    a.block_arrived(&me, li, block, list);
                });
            }
        }
    }

    // A block manifest arrived: its tiles are known, with their versions. A tile already shown in
    // another version is loaded again.
    fn block_arrived(&mut self, me: &Rc<RefCell<App>>, li: usize, block: (u32, i64, i64), list: BlockJson) {
        let level = block.0;
        for (x, z, version) in list.tiles {
            if Layer::block_of(level, x, z) != block {
                continue;
            }
            self.layers[li].levels[level as usize].insert((x, z));
            let key = (li, level, x, z);
            let before = self.versions.insert(key, version.clone());
            if before.is_some_and(|b| b != version) {
                self.reload(me, key);
            }
        }
        self.layers[li].blocks.insert(block, true);
        self.dirty = true;
    }

    // How many more tiles may be asked for now. Tiles still on their way for a layer that was left
    // only count against a wider limit, so they can't hold up the ones on screen.
    fn room(&self) -> usize {
        let over = self.over_layer().map(|(i, _)| i);
        let (mut shown, mut all) = (0, 0);
        for (key, t) in &self.textures {
            if matches!(t.state, TexState::Loading) {
                all += 1;
                shown += (key.0 == self.current || Some(key.0) == over) as usize;
            }
        }
        MAX_LOADING.saturating_sub(shown).min((MAX_LOADING * 2).saturating_sub(all))
    }

    fn request(&mut self, me: &Rc<RefCell<App>>, key: Key) {
        let (layer, level, x, z) = key;
        let asked = self.versions.get(&key).cloned();
        let from_cdn = !self.tiles_base.is_empty();
        let url = self.layers[layer].url(&self.tiles_base, level, x, z, asked.as_deref());
        self.textures.insert(key, Tex { state: TexState::Loading, used: self.frame });
        let image = match HtmlImageElement::new() {
            Ok(i) => i,
            Err(_) => return,
        };
        // WebGL takes a picture from another address only if it says it may be used anywhere.
        image.set_cross_origin(Some("anonymous"));
        let on_load = {
            let app = me.clone();
            let image = image.clone();
            Closure::once_into_js(move || {
                let mut a = app.borrow_mut();
                a.dirty = true;
                let used = a.frame;
                let state = match upload(&a.gl, &image) {
                    Some(texture) => TexState::Ready(texture),
                    None => TexState::Missing,
                };
                a.textures.insert(key, Tex { state, used });
                // It changed while it was on its way: this picture is already old.
                if a.versions.get(&key) != asked.as_ref() {
                    a.reload(&app, key);
                }
            })
        };
        let on_error = {
            let app = me.clone();
            let asked = self.versions.get(&key).cloned();
            Closure::once_into_js(move || {
                let mut a = app.borrow_mut();
                let used = a.frame;
                if from_cdn && !a.tiles_base.is_empty() {
                    // The CDN failed: from now on, tiles come from here. The next draw asks again.
                    a.tiles_base.clear();
                    a.textures.remove(&key);
                } else if a.versions.get(&key) == asked.as_ref() {
                    a.textures.insert(key, Tex { state: TexState::Missing, used });
                } else {
                    // It is there now; the next draw asks again.
                    a.textures.remove(&key);
                }
                a.dirty = true;
            })
        };
        image.set_onload(Some(on_load.unchecked_ref()));
        image.set_onerror(Some(on_error.unchecked_ref()));
        image.set_src(&url);
    }

    fn evict(&mut self) {
        if self.textures.len() <= MAX_TEXTURES {
            return;
        }
        let mut old: Vec<(u64, Key)> = self
            .textures
            .iter()
            .filter(|(_, t)| !matches!(t.state, TexState::Loading) && t.used + 2 < self.frame)
            .map(|(k, t)| (t.used, *k))
            .collect();
        old.sort();
        let excess = self.textures.len() - MAX_TEXTURES;
        for (_, key) in old.into_iter().take(excess) {
            if let Some(Tex { state: TexState::Ready(t), .. }) = self.textures.remove(&key) {
                self.gl.delete_texture(Some(&t));
            }
        }
    }

    fn quad(&self, x0: f64, y0: f64, x1: f64, y1: f64, uv: [f32; 4], texture: &WebGlTexture, alpha: f64) {
        let (w, h) = self.size();
        let gl = &self.gl;
        // Screen pixels to clip space, with y up.
        gl.uniform4f(
            Some(&self.u_rect),
            (x0 / w * 2.0 - 1.0) as f32,
            (1.0 - y1 / h * 2.0) as f32,
            (x1 / w * 2.0 - 1.0) as f32,
            (1.0 - y0 / h * 2.0) as f32,
        );
        // Texture rows go down, so the bottom of the quad takes the bottom of the image.
        gl.uniform4f(Some(&self.u_uv), uv[0], uv[3], uv[2], uv[1]);
        gl.uniform1f(Some(&self.u_alpha), alpha as f32);
        gl.bind_texture(GL::TEXTURE_2D, Some(texture));
        gl.draw_arrays(GL::TRIANGLE_STRIP, 0, 4);
    }

    // The coarse tile that can stand in for this one, if there is one that was never asked for.
    fn thumb(&self, (li, level, tx, tz): Key) -> Option<Key> {
        let up = (level + THUMB_UP).min(MAX_LEVEL);
        let n = 1i64 << (up - level);
        let key = (li, up, tx.div_euclid(n), tz.div_euclid(n));
        let layer = &self.layers[li];
        (!self.textures.contains_key(&key) && layer.known(up, key.2, key.3) && layer.levels[up as usize].contains(&(key.2, key.3))).then_some(key)
    }

    // Draws a layer from what has loaded, and asks for the tiles it lacks if `ask` is set.
    fn draw_layer(&mut self, me: &Rc<RefCell<App>>, li: usize, alpha: f64, ask: bool) {
        let level = self.level();
        let span = TILE * (1u64 << level) as f64;
        let (w, h) = self.size();
        let (bx0, bz0) = self.to_block(0.0, 0.0);
        let (bx1, bz1) = self.to_block(w, h);
        let (tx0, tz0) = ((bx0 / span).floor() as i64, (bz0 / span).floor() as i64);
        let (tx1, tz1) = ((bx1 / span).floor() as i64, (bz1 / span).floor() as i64);
        let mut wanted: Vec<Key> = Vec::new();
        let mut thumbs: Vec<Key> = Vec::new();
        if ask {
            self.want_blocks(me, li, level, (tx0, tz0, tx1, tz1));
            let up = (level + THUMB_UP).min(MAX_LEVEL);
            let n = 1i64 << (up - level);
            self.want_blocks(me, li, up, (tx0.div_euclid(n), tz0.div_euclid(n), tx1.div_euclid(n), tz1.div_euclid(n)));
        }
        for tz in tz0..=tz1 {
            for tx in tx0..=tx1 {
                if !self.layers[li].known(level, tx, tz) || !self.layers[li].levels[level as usize].contains(&(tx, tz)) {
                    continue;
                }
                let (sx0, sy0) = self.to_screen(tx as f64 * span, tz as f64 * span);
                let (sx1, sy1) = self.to_screen((tx + 1) as f64 * span, (tz + 1) as f64 * span);
                let key = (li, level, tx, tz);
                let frame = self.frame;
                let ready = match self.textures.get_mut(&key) {
                    Some(t) => {
                        t.used = frame;
                        match &t.state {
                            TexState::Ready(tex) => Some(tex.clone()),
                            _ => None,
                        }
                    }
                    None => {
                        wanted.push(key);
                        None
                    }
                };
                if let Some(tex) = ready {
                    self.quad(sx0, sy0, sx1, sy1, [0.0, 0.0, 1.0, 1.0], &tex, alpha);
                    continue;
                }
                // Stand in with the part of a coarser tile that covers this one.
                let mut covered = false;
                for up in 1..=MAX_LEVEL - level {
                    let parent = level + up;
                    let n = 1i64 << up;
                    let (px, pz) = (tx.div_euclid(n), tz.div_euclid(n));
                    if let Some(Tex { state: TexState::Ready(tex), used }) = self.textures.get_mut(&(li, parent, px, pz)) {
                        *used = frame;
                        let tex = tex.clone();
                        let part = 1.0 / n as f32;
                        let (ox, oz) = (tx.rem_euclid(n) as f32 * part, tz.rem_euclid(n) as f32 * part);
                        self.quad(sx0, sy0, sx1, sy1, [ox, oz, ox + part, oz + part], &tex, alpha);
                        covered = true;
                        break;
                    }
                }
                if let Some(thumb) = self.thumb(key).filter(|t| !covered && !thumbs.contains(t)) {
                    thumbs.push(thumb);
                }
            }
        }
        if !ask || wanted.is_empty() && thumbs.is_empty() {
            return;
        }
        // Load the coarse pictures of what is still blank first, then the tiles nearest the middle.
        let (mx, mz) = (self.cx / span, self.cz / span);
        wanted.sort_by(|a, b| {
            let da = (a.2 as f64 + 0.5 - mx).powi(2) + (a.3 as f64 + 0.5 - mz).powi(2);
            let db = (b.2 as f64 + 0.5 - mx).powi(2) + (b.3 as f64 + 0.5 - mz).powi(2);
            da.partial_cmp(&db).unwrap_or(std::cmp::Ordering::Equal)
        });
        let room = self.room();
        wanted.retain(|k| !thumbs.contains(k));
        for key in thumbs.into_iter().chain(wanted).take(room) {
            self.request(me, key);
        }
    }

    // Loads the coarse pictures of where a switch to the other dimension would land, so that it
    // has something to show at once.
    fn load_ahead(&mut self, me: &Rc<RefCell<App>>) {
        let Some((li, _)) = self.other_layer() else { return };
        if self.textures.values().any(|t| matches!(t.state, TexState::Loading)) {
            return;
        }
        let view = [self.cx, self.cz, self.scale];
        [self.cx, self.cz, self.scale] = self.landing(self.layers[li].dim);
        let level = self.level();
        let span = TILE * (1u64 << level) as f64;
        let (w, h) = self.size();
        let (a, b) = (self.to_block(0.0, 0.0), self.to_block(w, h));
        [self.cx, self.cz, self.scale] = view;
        let mut thumbs: Vec<Key> = Vec::new();
        let up = (level + THUMB_UP).min(MAX_LEVEL);
        let n = (span as i64) << (up - level);
        let at = |v: f64| (v as i64).div_euclid(n);
        self.want_blocks(me, li, up, (at(a.0), at(a.1), at(b.0), at(b.1)));
        for tz in (a.1 / span).floor() as i64..=(b.1 / span).floor() as i64 {
            for tx in (a.0 / span).floor() as i64..=(b.0 / span).floor() as i64 {
                if let Some(thumb) = self.thumb((li, level, tx, tz)).filter(|t| !thumbs.contains(t)) {
                    thumbs.push(thumb);
                }
            }
        }
        for key in thumbs.into_iter().take(MAX_LOADING) {
            self.request(me, key);
        }
    }

    fn draw_grid(&self) {
        let (w, h) = self.size();
        let ctx = &self.ctx;
        let d = dpr();
        let (bx0, bz0) = self.to_block(0.0, 0.0);
        let (bx1, bz1) = self.to_block(w, h);
        for (step, min_px, color) in [(16.0, 12.0 * d, "rgba(255,255,255,0.09)"), (512.0, 24.0 * d, "rgba(255,255,255,0.20)")] {
            if step * self.scale < min_px {
                continue;
            }
            ctx.set_stroke_style_str(color);
            ctx.set_line_width(1.0);
            ctx.begin_path();
            let mut x = (bx0 / step).floor() * step;
            while x <= bx1 {
                let (sx, _) = self.to_screen(x, 0.0);
                ctx.move_to(sx.round() + 0.5, 0.0);
                ctx.line_to(sx.round() + 0.5, h);
                x += step;
            }
            let mut z = (bz0 / step).floor() * step;
            while z <= bz1 {
                let (_, sy) = self.to_screen(0.0, z);
                ctx.move_to(0.0, sy.round() + 0.5);
                ctx.line_to(w, sy.round() + 0.5);
                z += step;
            }
            ctx.stroke();
        }
        // Name the regions once they're big enough to read.
        if 512.0 * self.scale >= 150.0 * d {
            ctx.set_font(&format!("600 {}px ui-sans-serif, system-ui, sans-serif", (11.0 * d).round()));
            ctx.set_text_baseline("top");
            ctx.set_fill_style_str("rgba(255,255,255,0.38)");
            let mut rz = (bz0 / 512.0).floor();
            while rz * 512.0 <= bz1 {
                let mut rx = (bx0 / 512.0).floor();
                while rx * 512.0 <= bx1 {
                    let (sx, sy) = self.to_screen(rx * 512.0, rz * 512.0);
                    let _ = ctx.fill_text(&format!("r.{}.{}", rx, rz), sx + 6.0 * d, sy + 6.0 * d);
                    rx += 1.0;
                }
                rz += 1.0;
            }
        }
    }

    fn draw_overlay(&mut self) {
        let (w, h) = self.size();
        self.ctx.clear_rect(0.0, 0.0, w, h);
        self.draw_patch(false);
        if self.show_grid {
            self.draw_grid();
        }
        self.draw_patch(true);
        self.markers.clear();
        let d = dpr();
        let ctx = self.ctx.clone();

        // The pin under the pointer goes on top.
        let mut order: Vec<usize> = (0..self.places.len()).collect();
        order.sort_by_key(|&i| {
            let p = &self.places[i];
            let lift = Some(i) == self.hovered || Some(i) == self.selected;
            (lift, p.at.1.floor() as i64)
        });
        for &i in &order {
            let p = &self.places[i];
            let big = Some(i) == self.hovered || Some(i) == self.selected;
            let (sx, sy) = self.to_screen(p.at.0, p.at.1);
            if sx < -60.0 || sy < -60.0 || sx > w + 60.0 || sy > h + 60.0 {
                continue;
            }
            let edge = if p.over { OVER_EDGE } else { EDGE };
            match p.kind {
                Kind::Biome => draw_badge(&ctx, sx, sy, BIOME_COLOR, edge, d, big),
                Kind::Waypoint => draw_waypoint(&ctx, sx, sy, &p.color, edge, d, big),
            }
            self.markers.push(Marker { sx, sy, place: i });
        }

        self.draw_track();
        self.draw_players();

        // The name of the one under the pointer. A selected one has its popup.
        let named = self.hovered.filter(|&i| Some(i) != self.selected);
        if let Some(m) = named.and_then(|i| self.markers.iter().find(|m| m.place == i)) {
            let p = &self.places[m.place];
            let name = if p.over { format!("{} · {}", p.name, p.dim.name()) } else { p.name.clone() };
            ctx.set_font(&format!("600 {}px ui-sans-serif, system-ui, sans-serif", (12.0 * d).round()));
            ctx.set_text_baseline("middle");
            let tw = ctx.measure_text(&name).map(|t| t.width()).unwrap_or(0.0);
            let (pad, lh) = (7.0 * d, 20.0 * d);
            let x = m.sx + 13.0 * d;
            shadow(&ctx, true, d);
            ctx.set_fill_style_str("rgba(16,18,25,0.86)");
            round_rect(&ctx, x, m.sy - lh / 2.0, tw + pad * 2.0, lh, lh / 2.0);
            ctx.fill();
            shadow(&ctx, false, d);
            ctx.set_fill_style_str("#f3f5fa");
            let _ = ctx.fill_text(&name, x + pad, m.sy + 0.5 * d);
        }
    }

    // The path from the History panel. In the dimension on show it is solid: faint where it is still
    // to come, bright up to the playhead. A trip to the other of the Overworld and the Nether is
    // dashed, in another colour, where it would be here, so a journey reads as one line. Badges mark
    // where it broke, and a dot the playhead.
    fn draw_track(&self) {
        if self.track.pieces.is_empty() && self.track.at.is_none() {
            return;
        }
        let here = self.layers.get(self.current).map(|l| l.dim).unwrap_or(Dim::Overworld);
        let d = dpr();
        let ctx = &self.ctx;
        ctx.save();
        ctx.set_line_join("round");
        ctx.set_line_cap("round");
        for piece in self.track.pieces.iter() {
            let there = dimension_of(&piece.dim);
            let Some(f) = track_factor(here, there) else { continue };
            let other = there != here;
            let dash = js_sys::Array::new();
            if other {
                dash.push(&JsValue::from_f64(6.0 * d));
                dash.push(&JsValue::from_f64(5.0 * d));
            }
            let _ = ctx.set_line_dash(&dash);
            ctx.set_global_alpha(piece.a.clamp(0.1, 1.0));
            let (faint, bright) = if other { ("rgba(124,196,255,0.45)", "#7cc4ff") } else { ("rgba(255,210,90,0.45)", "#ffd25a") };
            for (pass, color, width) in [(0, "rgba(10,12,18,0.6)", 6.0), (1, faint, 3.0), (2, bright, 3.0)] {
                ctx.set_stroke_style_str(color);
                ctx.set_line_width(width * d);
                ctx.begin_path();
                let mut first = true;
                for p in &piece.pts {
                    if pass == 2 && p[0] > self.track_at {
                        break;
                    }
                    let (sx, sy) = self.to_screen((p[1] + 0.5) * f, (p[2] + 0.5) * f);
                    if first {
                        ctx.move_to(sx, sy);
                        // A piece of one place still shows, as a dot.
                        ctx.line_to(sx + 0.01, sy);
                        first = false;
                    } else {
                        ctx.line_to(sx, sy);
                    }
                }
                ctx.stroke();
            }
        }
        ctx.set_global_alpha(1.0);
        let _ = ctx.set_line_dash(&js_sys::Array::new());
        ctx.set_font(&format!("{}px system-ui, sans-serif", (13.0 * d).round()));
        ctx.set_text_baseline("middle");
        for m in self.track.marks.iter().filter(|m| dimension_of(&m.dim) == here) {
            let (sx, sy) = self.to_screen(m.x + 0.5, m.z + 0.5);
            shadow(ctx, true, d);
            ctx.begin_path();
            let _ = ctx.arc(sx, sy, 11.0 * d, 0.0, TAU);
            ctx.set_fill_style_str("rgba(16,18,25,0.9)");
            ctx.fill();
            shadow(ctx, false, d);
            ctx.set_text_align("center");
            ctx.set_fill_style_str("#f3f5fa");
            let _ = ctx.fill_text(mark_glyph(&m.kind), sx, sy + 1.0 * d);
            if let Some(label) = m.label.as_deref().filter(|l| !l.is_empty()) {
                ctx.set_text_align("left");
                let w = ctx.measure_text(label).map(|m| m.width()).unwrap_or(0.0);
                ctx.set_fill_style_str("rgba(16,18,25,0.85)");
                ctx.fill_rect(sx + 14.0 * d, sy - 10.0 * d, w + 12.0 * d, 20.0 * d);
                ctx.set_fill_style_str("#f3f5fa");
                let _ = ctx.fill_text(label, sx + 20.0 * d, sy + 1.0 * d);
            }
        }
        ctx.set_text_align("center");
        // The playhead, where web/history.js worked out the player was then.
        let at = self.track.at.as_ref().and_then(|a| track_factor(here, dimension_of(&a.dim)).map(|f| (a.x * f, a.z * f)));
        if let Some((x, z)) = at {
            let (sx, sy) = self.to_screen(x + 0.5, z + 0.5);
            shadow(ctx, true, d);
            ctx.begin_path();
            let _ = ctx.arc(sx, sy, 7.0 * d, 0.0, TAU);
            ctx.set_fill_style_str("#f3f5fa");
            ctx.fill();
            shadow(ctx, false, d);
            ctx.begin_path();
            let _ = ctx.arc(sx, sy, 4.5 * d, 0.0, TAU);
            ctx.set_fill_style_str("#ff9f1c");
            ctx.fill();
        }
        if let Some((sx, sy, t, dim)) = self.track_hover {
            let mut text = clock_time(t);
            // What happened next, if soon.
            let next = self.track.marks.iter().filter_map(|m| Some((m.t?, m.before.as_deref()?))).filter(|(mt, _)| *mt >= t && *mt - t <= 15.0 * 60_000.0).min_by(|a, b| a.0.total_cmp(&b.0));
            if let Some((mt, before)) = next {
                let minutes = ((mt - t) / 60_000.0).round();
                if minutes < 1.0 {
                    text.push_str(&format!(" \u{b7} just before {}", before));
                } else {
                    text.push_str(&format!(" \u{b7} {} min before {}", minutes, before));
                }
            }
            if dim != here {
                text.push_str(&format!(" \u{b7} {}", dim.name()));
            }
            ctx.set_text_align("left");
            let w = ctx.measure_text(&text).map(|m| m.width()).unwrap_or(0.0);
            let (bx, by) = (sx + 12.0 * d, sy - 30.0 * d);
            shadow(ctx, true, d);
            ctx.set_fill_style_str("rgba(16,18,25,0.92)");
            ctx.fill_rect(bx, by, w + 16.0 * d, 22.0 * d);
            shadow(ctx, false, d);
            ctx.set_fill_style_str("#f3f5fa");
            let _ = ctx.fill_text(&text, bx + 8.0 * d, by + 11.5 * d);
            ctx.begin_path();
            let _ = ctx.arc(sx, sy, 4.0 * d, 0.0, TAU);
            ctx.set_fill_style_str("#f3f5fa");
            ctx.fill();
        }
        ctx.restore();
    }

    // The place on the drawn path nearest a screen point, if it is close: on screen, the time there
    // (between two places, in proportion) and its dimension. Where the path crosses itself, the time
    // nearest the playhead wins.
    fn track_hit(&self, sx: f64, sy: f64) -> Option<(f64, f64, f64, Dim)> {
        let here = self.layers.get(self.current).map(|l| l.dim).unwrap_or(Dim::Overworld);
        let reach = 14.0 * dpr();
        let mut best: Option<(f64, f64, (f64, f64, f64, Dim))> = None;
        for piece in self.track.pieces.iter() {
            let there = dimension_of(&piece.dim);
            let Some(f) = track_factor(here, there) else { continue };
            let screen: Vec<(f64, f64, f64)> = piece.pts.iter().map(|p| {
                let (x, y) = self.to_screen((p[1] + 0.5) * f, (p[2] + 0.5) * f);
                (x, y, p[0])
            }).collect();
            for k in 0..screen.len() {
                let a = screen[k];
                let b = screen.get(k + 1).copied().unwrap_or(a);
                let (dx, dy) = (b.0 - a.0, b.1 - a.1);
                let len = dx * dx + dy * dy;
                let u = if len > 0.0 { (((sx - a.0) * dx + (sy - a.1) * dy) / len).clamp(0.0, 1.0) } else { 0.0 };
                let (px, py) = (a.0 + u * dx, a.1 + u * dy);
                let dist = ((px - sx).powi(2) + (py - sy).powi(2)).sqrt();
                if dist > reach {
                    continue;
                }
                let t = a.2 + u * (b.2 - a.2);
                let off = if self.track_at.is_finite() { (t - self.track_at).abs() } else { 0.0 };
                let better = match best {
                    None => true,
                    // Within a couple of pixels, the nearer time wins.
                    Some((bd, bo, _)) => dist + 2.0 * dpr() < bd || (dist < bd + 2.0 * dpr() && off < bo),
                };
                if better {
                    best = Some((dist, off, (px, py, t, there)));
                }
            }
        }
        best.map(|b| b.2)
    }

    // Players' markers in the dimension on show: a dot with a point for the way they face, and the
    // friend's name.
    fn draw_players(&self) {
        let (w, h) = self.size();
        let d = dpr();
        let t = now();
        let ctx = &self.ctx;
        // A map without land yet shows where the Overworld would be.
        let here = Some(self.layers.get(self.current).map(|l| l.dim).unwrap_or(Dim::Overworld));
        let mut shown = Vec::new();
        for (id, p) in self.players.iter() {
            if Some(p.dim) != here {
                continue;
            }
            let [x, z, yaw] = p.at(t);
            let alpha = p.alpha(t);
            shown.push(format!("{}:{:.2},{:.2},{:.1},{:.2}", id, x, z, yaw, alpha));
            let (sx, sy) = self.to_screen(x, z);
            if sx < -60.0 || sy < -60.0 || sx > w + 60.0 || sy > h + 60.0 || alpha <= 0.0 {
                continue;
            }
            ctx.save();
            ctx.set_global_alpha(alpha);
            // 0 is south and 90 west: on the map, south is down.
            let a = yaw.to_radians();
            let (dx, dy) = (-a.sin(), a.cos());
            let face = p.name.as_ref().and_then(|n| self.faces.get(n)).filter(|img| img.complete() && img.natural_width() > 0);
            if let Some(img) = face {
                // The face, pixel for pixel, in a thin frame, with a small arrow beyond it for the heading.
                let half = 10.0 * d;
                let tip = half * 1.42 + 7.0 * d;
                let base = half * 1.42 + 1.0 * d;
                shadow(ctx, true, d);
                ctx.begin_path();
                ctx.move_to(sx + dx * tip, sy + dy * tip);
                ctx.line_to(sx + dx * base - dy * 5.0 * d, sy + dy * base + dx * 5.0 * d);
                ctx.line_to(sx + dx * base + dy * 5.0 * d, sy + dy * base - dx * 5.0 * d);
                ctx.close_path();
                ctx.set_fill_style_str(PLAYER_COLOR);
                ctx.fill();
                ctx.set_fill_style_str(EDGE);
                ctx.fill_rect(sx - half - 2.0 * d, sy - half - 2.0 * d, 2.0 * half + 4.0 * d, 2.0 * half + 4.0 * d);
                shadow(ctx, false, d);
                ctx.set_image_smoothing_enabled(false);
                let _ = ctx.draw_image_with_html_image_element_and_dw_and_dh(img, sx - half, sy - half, 2.0 * half, 2.0 * half);
                if let Some(name) = &p.name {
                    name_tag(ctx, name, sx, sy - half - 12.0 * d, d);
                }
                ctx.restore();
                continue;
            }
            let (r, tip) = (7.0 * d, 15.0 * d);
            shadow(ctx, true, d);
            ctx.begin_path();
            ctx.move_to(sx + dx * tip, sy + dy * tip);
            ctx.line_to(sx - dy * r * 0.9, sy + dx * r * 0.9);
            ctx.line_to(sx + dy * r * 0.9, sy - dx * r * 0.9);
            ctx.close_path();
            ctx.set_fill_style_str(EDGE);
            ctx.fill();
            ctx.begin_path();
            let _ = ctx.arc(sx, sy, r, 0.0, std::f64::consts::TAU);
            ctx.set_fill_style_str(EDGE);
            ctx.fill();
            shadow(ctx, false, d);
            ctx.begin_path();
            let _ = ctx.arc(sx, sy, r - 2.0 * d, 0.0, std::f64::consts::TAU);
            ctx.set_fill_style_str(PLAYER_COLOR);
            ctx.fill();
            if let Some(name) = &p.name {
                name_tag(ctx, name, sx, sy - r - 12.0 * d, d);
            }
            ctx.restore();
        }
        // For tests: what is drawn, in blocks.
        shown.sort();
        let _ = self.overlay.set_attribute("data-players", &shown.join(";"));
    }

    // Where a player is now, or that they are gone.
    fn player_changed(&mut self, e: PlayerEvent) {
        let t = now();
        if e.gone {
            if let Some(p) = self.players.get_mut(&e.id) {
                p.gone_at.get_or_insert(t);
            }
            return;
        }
        let dim = dimension_of(&e.dimension);
        let to = [e.x + 0.5, e.z + 0.5, e.yaw];
        let keep = match self.players.get(&e.id) {
            Some(p) if p.gone_at.is_none() && p.dim == dim => {
                let cur = p.at(t);
                let gap = (t - p.start).clamp(300.0, MOVE_MS);
                let far = ((to[0] - cur[0]).powi(2) + (to[1] - cur[1]).powi(2)).sqrt();
                (far / (gap / 1000.0) <= JUMP_SPEED).then_some((cur, gap, p.born))
            }
            _ => None,
        };
        let player = match keep {
            Some((cur, gap, born)) => {
                // The short way round.
                let turn = (to[2] - cur[2]).rem_euclid(360.0);
                let turn = if turn > 180.0 { turn - 360.0 } else { turn };
                Player { name: e.name, dim, from: cur, to: [to[0], to[1], cur[2] + turn], start: t, dur: gap, born, gone_at: None }
            }
            None => {
                let born = match self.players.get(&e.id) {
                    Some(p) if p.gone_at.is_none() => p.born,
                    _ => t,
                };
                Player { name: e.name, dim, from: to, to, start: t, dur: 0.0, born, gone_at: None }
            }
        };
        self.players.insert(e.id, player);
    }

    // Recomputes what to pin for the current layer and the toggles.
    fn refresh_places(&mut self) {
        self.places.clear();
        self.hovered = None;
        self.select(None);
        let here = self.layers.get(self.current).map(|l| l.dim);
        let other = self.over_layer().map(|(i, _)| self.layers[i].dim);
        if let Some(home) = here {
            for dim in [Some(home), other].into_iter().flatten() {
                let over = dim != home;
                let blocks = 1.0 / self.portal_factor(dim);
                let at = |x: i64, z: i64| ((x as f64 + 0.5) * blocks, (z as f64 + 0.5) * blocks);
                if self.show_waypoints {
                    for w in &self.waypoints {
                        if dimension_of(&w.dimension) != dim {
                            continue;
                        }
                        self.places.push(Place {
                            kind: Kind::Waypoint,
                            dim,
                            at: at(w.x, w.z),
                            over,
                            name: w.name.clone(),
                            x: w.x,
                            y: w.y.unwrap_or(0),
                            z: w.z,
                            color: format!("#{}", w.color),
                            detail: String::new(),
                            sub: String::new(),
                            id: w.id.clone(),
                            has_y: w.y.is_some(),
                        });
                    }
                }
            }
        }
        self.render_list();
        self.listed_at = None;
        self.render_biomes();
        self.dirty = true;
    }

    // The middle of the uncovered part of the map, in blocks.
    fn middle(&self) -> (i64, i64) {
        ((self.cx + self.left_inset() / 2.0 / self.scale).floor() as i64, self.cz.floor() as i64)
    }

    // Where a layer's biomes are among those the server has: a cave slice has its own, and the rest
    // go by their dimension's.
    fn biomes_of(&self, layer: &Layer) -> Option<usize> {
        let find = |path: &[String]| self.biomes.iter().position(|b| b.path == path);
        let own = matches!(layer.view, View::Slice(..)).then(|| find(&layer.path)).flatten();
        own.or_else(|| find(&layer.dim_folders))
    }

    // This view's biome patches, and from the dimension's other heights those of cave biomes and of
    // any that this view has none of. The rest would only repeat the land above.
    fn areas(&self) -> Vec<PatchAt> {
        let Some(here) = self.layers.get(self.current) else { return Vec::new() };
        let own = self.biomes_of(here);
        let mut out: Vec<PatchAt> = Vec::new();
        let mut kinds: HashSet<&str> = HashSet::new();
        if let Some(b) = own {
            out.extend((0..self.biomes[b].areas.len()).map(|i| (b, i)));
            kinds.extend(self.biomes[b].areas.iter().map(|a| a.0.as_str()));
        }
        for (b, other) in self.biomes.iter().enumerate() {
            let same = other.path == here.dim_folders || self.slice_with(b).is_some_and(|i| self.layers[i].dim_folders == here.dim_folders);
            if Some(b) != own && same {
                out.extend(other.areas.iter().enumerate().filter(|(_, a)| is_cave(&a.0) || !kinds.contains(a.0.as_str())).map(|(i, _)| (b, i)));
            }
        }
        out
    }

    // The cave map that these biomes are for; None for a dimension's surface.
    fn slice_with(&self, biomes: usize) -> Option<usize> {
        let path = &self.biomes.get(biomes)?.path;
        self.layers.iter().position(|l| matches!(l.view, View::Slice(..)) && l.path == *path)
    }

    // Where a patch is, if this view doesn't show it.
    fn elsewhere(&self, biomes: usize) -> Option<String> {
        if self.layers.get(self.current).and_then(|l| self.biomes_of(l)) == Some(biomes) {
            return None;
        }
        Some(match self.slice_with(biomes).map(|i| self.layers[i].view) {
            Some(View::Slice(from, to)) => format!("Caves, {}", slice_text((from, to))),
            _ => "Surface".into(),
        })
    }

    // Lists the biomes found, nearest the middle of the map first: the nearest patch of each, or
    // the nearest patches of those that match a search. Does nothing if the map hasn't moved.
    fn render_biomes(&mut self) {
        let at = self.middle();
        if self.listed_at == Some(at) {
            return;
        }
        self.listed_at = Some(at);
        let far = |x: i64, z: i64| (((x - at.0) as f64).powi(2) + ((z - at.1) as f64).powi(2)).sqrt();
        let q = self.biome_search.trim().to_lowercase();
        let area = |(b, i): PatchAt| &self.biomes[b].areas[i];
        let mut order = self.areas();
        let none = order.is_empty();
        // What this view shows comes first, then what is at other heights.
        let own = self.layers.get(self.current).and_then(|l| self.biomes_of(l));
        let away = |a: PatchAt| Some(a.0) != own;
        order.sort_by(|&a, &b| away(a).cmp(&away(b)).then(far(area(a).1, area(a).2).total_cmp(&far(area(b).1, area(b).2))));
        let kinds: HashSet<&str> = order.iter().map(|&a| area(a).0.as_str()).collect();
        let list: Element = element("biome-list");
        list.set_inner_html("");
        self.pointed.focused.set(None);
        let mut seen: HashSet<&str> = HashSet::new();
        // Kinds of biome are few, but patches of one grow with the map, so a search lists only some.
        let limit = if q.is_empty() { usize::MAX } else { self.biome_limit };
        let mut matches = 0;
        for i in order {
            let (id, x, z, _) = area(i);
            let name = biome_name(id);
            let first = seen.insert(id);
            if (q.is_empty() && !first) || (!q.is_empty() && !name.to_lowercase().contains(&q)) {
                continue;
            }
            matches += 1;
            if matches > limit {
                continue;
            }
            let item = el("li", "", "");
            let button = el("button", "place", "");
            let _ = button.set_attribute("type", "button");
            let _ = button.set_attribute("data-area", &format!("{},{}", i.0, i.1));
            let _ = button.set_attribute("data-at", &format!("{},{}", x, z));
            let blocks = far(*x, *z);
            let arrow = el("span", "arrow", "");
            let turn = ((x - at.0) as f64).atan2((at.1 - z) as f64).to_degrees();
            let _ = arrow.set_attribute("style", &format!("transform:rotate({:.0}deg)", turn));
            let _ = arrow.set_attribute("aria-hidden", "true");
            let text = el("span", "place-text", "");
            let _ = text.append_child(&el("span", "place-name", &name));
            let how_far = if blocks < 8.0 {
                format!("Here · {}, {}", x, z)
            } else {
                format!("{} blocks {} · {}, {}", grouped(blocks.round() as i64), compass(turn), x, z)
            };
            let _ = text.append_child(&el("span", "place-xyz", &how_far));
            if let Some(place) = self.elsewhere(i.0) {
                let _ = text.append_child(&el("span", "place-xyz", &place));
            }
            let _ = button.append_child(&arrow);
            let _ = button.append_child(&text);
            let _ = item.append_child(&button);
            let _ = list.append_child(&item);
        }
        if list.child_element_count() == 0 {
            let text = if none { "No biomes known yet" } else { "Not found on the explored land yet" };
            let _ = list.append_child(&el("li", "place-empty", text));
        }
        if matches > limit {
            let item = el("li", "", "");
            let more = el("button", "more", &format!("Show more ({} left)", grouped((matches - limit) as i64)));
            let _ = more.set_attribute("type", "button");
            let _ = more.set_attribute("data-more", "");
            let _ = item.append_child(&more);
            let _ = list.append_child(&item);
        }
        element::<Element>("biomes-count").set_text_content(Some(&kinds.len().to_string()));
    }

    // Lists the next patches of a search, and moves the focus to the first of them.
    fn more_biomes(&mut self) {
        let list: Element = element("biome-list");
        let (top, first) = (list.scroll_top(), self.biome_limit);
        self.biome_limit += PATCHES;
        self.listed_at = None;
        self.render_biomes();
        if let Some(button) = list.query_selector(&format!("li:nth-child({}) > button", first + 1)).ok().flatten() {
            let _ = button.unchecked_into::<HtmlElement>().focus();
        }
        // Last, as focusing a row can scroll to it.
        list.set_scroll_top(top);
    }

    // Flies to a biome patch and pins it, in a view that shows it.
    fn show_area(&mut self, (b, i): PatchAt) {
        let Some((id, x, z, cells)) = self.biomes.get(b).and_then(|b| b.areas.get(i)).cloned() else { return };
        if self.elsewhere(b).is_some() {
            match self.slice_with(b) {
                Some(slice) => self.set_layer(slice),
                None => self.choose("Surface", self.night, None),
            }
        }
        let Some(dim) = self.layers.get(self.current).map(|l| l.dim) else { return };
        self.select(None);
        self.pinned_in = b;
        self.places.push(Place {
            kind: Kind::Biome,
            dim,
            at: (x as f64 + 0.5, z as f64 + 0.5),
            over: false,
            name: biome_name(&id),
            x,
            y: 0,
            z,
            color: BIOME_COLOR.into(),
            id: String::new(),
            has_y: false,
            detail: String::new(),
            sub: format!("Middle of a patch of {} blocks", grouped(cells * 16)),
        });
        // Close enough that a small patch shows around its pin.
        let side = (cells as f64).sqrt() * 4.0;
        let goal = self.scale.log2().max((72.0 * dpr() / side).log2().clamp(-1.0, 3.0));
        let (cx, cz) = self.centre_for(x as f64 + 0.5, z as f64 + 0.5, goal);
        self.fly_to(cx, cz, goal);
        self.select(Some(self.places.len() - 1));
    }

    fn render_list(&self) {
        let list: Element = element("place-list");
        list.set_inner_html("");
        let q = self.search.trim().to_lowercase();
        let count = self.places.iter().filter(|p| p.kind != Kind::Biome).count();
        let mut shown = 0;
        for (i, p) in self.places.iter().enumerate() {
            if p.kind == Kind::Biome {
                continue;
            }
            let haystack = format!("{} {} {}", p.name, p.detail, p.sub).to_lowercase();
            if !q.is_empty() && !haystack.contains(&q) {
                continue;
            }
            let item = el("li", "", "");
            let button = el("button", if Some(i) == self.selected { "place active" } else { "place" }, "");
            let _ = button.set_attribute("type", "button");
            let _ = button.set_attribute("data-i", &i.to_string());
            let swatch = el("span", swatch_class(p.kind), "");
            let _ = swatch.set_attribute("style", &format!("background:{}", p.color));
            let text = el("span", "place-text", "");
            let _ = text.append_child(&el("span", "place-name", &p.name));
            let xyz = if p.has_y { format!("{}, {}, {}", p.x, p.y, p.z) } else { format!("{}, {}", p.x, p.z) };
            let _ = text.append_child(&el("span", if p.over { "place-xyz over" } else { "place-xyz" }, &format!("{}{}", place_dim(p), xyz)));
            let _ = button.append_child(&swatch);
            let _ = button.append_child(&text);
            let _ = item.append_child(&button);
            let _ = list.append_child(&item);
            shown += 1;
        }
        if shown == 0 {
            let text = if count == 0 { "Nothing pinned here yet" } else { "No matches" };
            let _ = list.append_child(&el("li", "place-empty", text));
        }
        element::<Element>("places-count").set_text_content(Some(&count.to_string()));
    }

    // Opens the popup for a place, or closes it.
    fn select(&mut self, i: Option<usize>) {
        let changed = self.selected != i;
        // A pinned biome comes last, and goes when anything else is selected.
        if let Some(last) = self.places.len().checked_sub(1) {
            if self.places[last].kind == Kind::Biome && i != Some(last) {
                self.places.pop();
                self.markers.retain(|m| m.place != last);
                self.hovered = self.hovered.filter(|&h| h != last);
            }
        }
        self.selected = i.filter(|&i| i < self.places.len());
        self.dirty = true;
        let info: HtmlElement = element("info");
        let Some(i) = self.selected else {
            info.set_hidden(true);
            if changed {
                self.render_list();
            }
            return;
        };
        info.set_inner_html("");
        let p = self.places[i].clone();
        let head = el("div", "pop-head", "");
        let swatch = el("span", swatch_class(p.kind), "");
        let _ = swatch.set_attribute("style", &format!("background:{}", p.color));
        let close = el("button", "pop-close", "×");
        let _ = close.set_attribute("type", "button");
        let _ = close.set_attribute("aria-label", "Close");
        let _ = close.set_attribute("data-close", "");
        let _ = head.append_child(&swatch);
        let _ = head.append_child(&el("strong", "", &p.name));
        let _ = head.append_child(&close);
        let _ = info.append_child(&head);
        let xyz = el("div", "pop-xyz", "");
        for (axis, v) in [("X", p.x), ("Y", p.y), ("Z", p.z)] {
            // A biome patch has no height of its own, nor has every waypoint.
            if !p.has_y && axis == "Y" {
                continue;
            }
            let part = el("span", "", "");
            let _ = part.append_child(&el("b", "", axis));
            let _ = part.append_child(&doc().create_text_node(&v.to_string()));
            let _ = xyz.append_child(&part);
        }
        let _ = info.append_child(&xyz);
        if p.over {
            let _ = info.append_child(&el("div", "pop-sub over", &format!("In the {}", p.dim.name())));
        }
        if !p.detail.is_empty() {
            let _ = info.append_child(&el("div", "pop-detail", &p.detail));
        }
        if !p.sub.is_empty() {
            let _ = info.append_child(&el("div", "pop-sub", &p.sub));
        }
        let there = match p.dim {
            Dim::Nether => format!("Overworld ≈ {}, {}", p.x * 8, p.z * 8),
            Dim::Overworld => format!("Nether ≈ {}, {}", p.x.div_euclid(8), p.z.div_euclid(8)),
            _ => String::new(),
        };
        if !there.is_empty() {
            let _ = info.append_child(&el("div", "pop-sub", &there));
        }
        let actions = el("div", "pop-actions", "");
        let xyz = if p.has_y { format!("{} {} {}", p.x, p.y, p.z) } else { format!("{} {}", p.x, p.z) };
        for (label, text) in [("Copy coordinates", xyz)] {
            // Both labels sit in one cell, one of them hidden, so the button keeps its size.
            let b = el("button", "copy", "");
            let _ = b.append_child(&el("span", "copy-label", label));
            let _ = b.append_child(&el("span", "copy-done", "Copied"));
            let _ = b.set_attribute("type", "button");
            let _ = b.set_attribute("data-copy", &text);
            let _ = actions.append_child(&b);
        }
        // Friends who are signed in may change any waypoint; web/account.js does that.
        if p.kind == Kind::Waypoint {
            if let Some(w) = self.waypoints.iter().find(|w| w.id == p.id) {
                let edit = el("button", "signed-only", "Edit");
                let _ = edit.set_attribute("type", "button");
                let fields = serde_json::json!({"id": w.id, "name": w.name, "color": w.color, "dimension": w.dimension, "x": w.x, "y": w.y, "z": w.z});
                let _ = edit.set_attribute("data-wp-edit", &fields.to_string());
                let _ = actions.append_child(&edit);
                let gone = el("button", "signed-only", "Delete");
                let _ = gone.set_attribute("type", "button");
                let _ = gone.set_attribute("data-wp-delete", &w.id);
                let _ = gone.set_attribute("data-wp-name", &w.name);
                let _ = actions.append_child(&gone);
            }
        }
        let _ = info.append_child(&actions);
        info.set_hidden(false);
        self.place_popup();
        if changed {
            self.render_list();
        }
    }

    // Keeps the popup over its pin as the map moves.
    fn place_popup(&self) {
        let Some(i) = self.selected else { return };
        let info: HtmlElement = element("info");
        let d = dpr();
        let at = self.places[i].at;
        let (sx, sy) = self.to_screen(at.0, at.1);
        let style = info.style();
        let _ = style.set_property("left", &format!("{}px", sx / d));
        let _ = style.set_property("top", &format!("{}px", sy / d - 10.0));
    }

    fn hit(&self, sx: f64, sy: f64) -> Option<usize> {
        let reach = 14.0 * dpr();
        let mut best: Option<(usize, f64)> = None;
        for m in self.markers.iter() {
            let d = ((m.sx - sx).powi(2) + (m.sy - sy).powi(2)).sqrt();
            if d <= reach && best.map(|(_, bd)| d <= bd).unwrap_or(true) {
                best = Some((m.place, d));
            }
        }
        best.map(|(i, _)| i)
    }

    fn hover(&mut self, sx: f64, sy: f64) {
        let hit = self.hit(sx, sy);
        let on_track = if hit.is_none() { self.track_hit(sx, sy) } else { None };
        if on_track.is_some() || self.track_hover.is_some() {
            self.track_hover = on_track;
            self.dirty = true;
        }
        if hit != self.hovered {
            self.hovered = hit;
            self.dirty = true;
        }
        let _ = self.canvas.style().set_property("cursor", if hit.is_some() || on_track.is_some() { "pointer" } else { "" });
    }

    // Moves the map just enough that the playhead's place is well inside the view, clear of the
    // panels and the timeline, so that scrubbing shows where the player went.
    fn follow_track(&mut self) {
        let here = self.layers.get(self.current).map(|l| l.dim).unwrap_or(Dim::Overworld);
        let Some(at) = self.track.at.as_ref() else { return };
        let Some(f) = track_factor(here, dimension_of(&at.dim)) else { return };
        let (sx, sy) = self.to_screen((at.x + 0.5) * f, (at.z + 0.5) * f);
        let (w, h) = self.size();
        let d = dpr();
        let left = self.left_inset().min(w * 0.5) + w * 0.06;
        let (x0, x1, y0, y1) = (left, w * 0.88, h * 0.15, h - 150.0 * d);
        if x1 <= x0 || y1 <= y0 {
            return;
        }
        let dx = if sx < x0 { sx - x0 } else if sx > x1 { sx - x1 } else { 0.0 };
        let dy = if sy < y0 { sy - y0 } else if sy > y1 { sy - y1 } else { 0.0 };
        if dx != 0.0 || dy != 0.0 {
            self.fly = None;
            self.cx += dx / self.scale;
            self.cz += dy / self.scale;
            self.dirty = true;
        }
    }

    // A click or tap on the path moves the History panel's playhead there.
    fn seek_track(&mut self, sx: f64, sy: f64) -> bool {
        let Some(found) = self.track_hit(sx, sy) else { return false };
        self.track_hover = Some(found);
        self.dirty = true;
        let el: Element = element("overlay");
        let _ = el.set_attribute("data-track-seek", &found.2.to_string());
        // Told once this event is done with the app: web/history.js answers with "track" at once,
        // whose listener needs the app, which the pointer's handler still holds.
        wasm_bindgen_futures::spawn_local(async move {
            if let Ok(event) = web_sys::Event::new("track-seek") {
                let _ = el.dispatch_event(&event);
            }
        });
        true
    }

    fn show_cursor(&mut self, me: &Rc<RefCell<App>>, sx: f64, sy: f64) {
        self.pointer = Some((sx, sy));
        let (bx, bz) = self.to_block(sx, sy);
        let (x, z) = (bx.floor() as i64, bz.floor() as i64);
        element::<HtmlElement>("cursor-biome").set_inner_text(&self.biome_at(me, x, z));
        element::<HtmlElement>("cursor").set_inner_text(&format!("X {}   Z {}", grouped(x), grouped(z)));
        let other = self.over_layer().map(|(i, factor)| {
            let across = |b: f64| grouped((b * factor).floor() as i64);
            format!("{} X {}, Z {}", self.layers[i].dim.name(), across(bx), across(bz))
        });
        element::<HtmlElement>("cursor-over").set_inner_text(&other.unwrap_or_default());
        element::<HtmlElement>("cursor-sub").set_inner_text(&format!(
            "Chunk {}, {}  ·  Region {}, {}",
            x.div_euclid(16),
            z.div_euclid(16),
            x.div_euclid(512),
            z.div_euclid(512)
        ));
    }

    // The biome at a block, or why there is none to name. The first time a region is asked about, this
    // fetches its biomes, and the readout follows when they arrive.
    fn biome_at(&mut self, me: &Rc<RefCell<App>>, x: i64, z: i64) -> String {
        const UNKNOWN: &str = "Not explored yet";
        let (rx, rz) = (x.div_euclid(512), z.div_euclid(512));
        let here = self.layers.get(self.current).filter(|l| l.may_have(0, rx, rz));
        let Some(layer) = here else { return UNKNOWN.into() };
        // The server lists a region's biomes some seconds after its tiles.
        const LATER: &str = "Biome not known yet";
        let Some(biomes) = self.biomes_of(layer) else { return LATER.into() };
        let key = (url_of(&self.biomes[biomes].path), rx, rz);
        self.ask_region(me, &key);
        let known = match self.cells.get(&key) {
            Some(Region::Known(known)) => known,
            Some(Region::Loading) => return String::new(),
            _ => return LATER.into(),
        };
        let at = z.rem_euclid(512) as usize / 4 * CELLS + x.rem_euclid(512) as usize / 4;
        let cell = known.cells.get(at).copied().unwrap_or(0);
        known.ids.get(cell as usize).filter(|id| !id.is_empty()).map(|id| biome_name(id)).unwrap_or(UNKNOWN.into())
    }

    // Fetches a region's biomes, unless they have been asked for.
    fn ask_region(&mut self, me: &Rc<RefCell<App>>, key: &(String, i64, i64)) {
        if self.cells.contains_key(key) {
            return;
        }
        self.cells.insert(key.clone(), Region::Loading);
        let (me, key) = (me.clone(), key.clone());
        wasm_bindgen_futures::spawn_local(async move {
            let region = fetch_region(&key).await.map(Region::Known).unwrap_or(Region::Missing);
            let mut a = me.borrow_mut();
            a.cells.insert(key, region);
            if let Some((sx, sy)) = a.pointer {
                a.show_cursor(&me, sx, sy);
            }
        });
    }

    // Lights up the patch pointed at in the list, or else the one whose popup is open.
    fn light_patch(&mut self, me: &Rc<RefCell<App>>) {
        let time = now();
        let passed = time - self.lit_at;
        self.lit_at = time;
        let Some(here) = self.layers.get(self.current).map(|l| l.dim_path.clone()) else { return };
        let pinned = self.selected.and_then(|i| self.places.get(i)).filter(|p| p.kind == Kind::Biome).map(|p| (self.pinned_in, p.x, p.z));
        let wanted = self.pointed.over.get().or(self.pointed.focused.get()).or(pinned);
        let wanted = wanted.and_then(|(b, x, z)| Some((url_of(&self.biomes.get(b)?.path), x, z)));
        if wanted != self.wanted {
            self.wanted = wanted;
            self.wanted_since = time;
            self.spread = None;
        }
        // Another dimension's patch. A slice's folders are inside its dimension's.
        if self.lit.as_ref().is_some_and(|(key, _)| key.0 != here && !key.0.starts_with(&format!("{}/", here))) {
            self.lit = None;
            self.light = 0.0;
            self.dirty = true;
        }
        if let Some(key) = self.wanted.clone() {
            if !self.shapes.contains_key(&key) && time - self.wanted_since >= REST_MS {
                self.spread_on(me, &key);
            }
            if let Some(Some(shape)) = self.shapes.get(&key) {
                if !self.lit.as_ref().is_some_and(|(_, s)| Rc::ptr_eq(s, shape)) {
                    self.lit = Some((key, shape.clone()));
                    self.dirty = true;
                }
            }
        }
        // Nothing gets dimmed for a patch that is out of view.
        let on = matches!(&self.lit, Some((key, shape)) if Some(key) == self.wanted.as_ref() && self.in_view(shape));
        let step = passed / LIGHT_MS;
        let light = if on { (self.light + step).min(1.0) } else { (self.light - step).max(0.0) };
        if light != self.light {
            self.light = light;
            self.dirty = true;
        }
        if light == 0.0 && !on && self.lit.as_ref().map(|(key, _)| key) != self.wanted.as_ref() {
            self.lit = None;
        }
    }

    fn in_view(&self, shape: &Shape) -> bool {
        let (w, h) = self.size();
        let (x0, z0) = self.to_block(0.0, 0.0);
        let (x1, z1) = self.to_block(w, h);
        let across = |west: i64, east: i64| (west as f64) < x1 && east as f64 > x0;
        let down = |north: i64, south: i64| (north as f64) < z1 && south as f64 > z0;
        let b = shape.bounds;
        across(b.0, b.2) && down(b.1, b.3) && shape.rows.iter().any(|&(z, west, east)| down(z, z + 4) && across(west, east))
    }

    // Works on a patch's shape for one frame's worth.
    fn spread_on(&mut self, me: &Rc<RefCell<App>>, key: &PatchKey) {
        let mut s = self.spread.take().filter(|s| s.key == *key).unwrap_or_else(|| Spread::new(key.clone()));
        let waited = std::mem::take(&mut s.waiting);
        s.next.extend(waited);
        for _ in 0..STEPS {
            let Some((x, z, at)) = s.next.pop() else { break };
            let i = match s.reached.get(&(x, z)) {
                Some(&Some(i)) => i,
                Some(None) => continue,
                None => {
                    let region = (key.0.clone(), x, z);
                    // Asking for a region that isn't there would only get an error.
                    if !self.layers.iter().any(|l| (l.dim_path == key.0 || l.url_path == key.0) && l.may_have(0, x, z)) {
                        s.reached.insert((x, z), None);
                        continue;
                    }
                    self.ask_region(me, &region);
                    match self.cells.get(&region) {
                        Some(Region::Known(known)) => {
                            if s.masks.is_empty() {
                                // The first cell says which biome it is; index 0 is unexplored.
                                let first = known.cells.get(at).copied().filter(|&c| c != 0);
                                s.id = first.and_then(|c| known.ids.get(c as usize)).cloned().unwrap_or_default();
                                if s.id.is_empty() {
                                    s.next.clear();
                                    break;
                                }
                            }
                            let same = known.ids.iter().position(|id| *id == s.id);
                            let mut mask: Vec<u8> = known.cells.iter().map(|&c| if Some(c as usize) == same { SAME } else { OTHER }).collect();
                            mask.resize(CELLS * CELLS, OTHER);
                            s.masks.push((x, z, mask));
                            s.reached.insert((x, z), Some(s.masks.len() - 1));
                            s.masks.len() - 1
                        }
                        Some(Region::Loading) => {
                            s.waiting.push((x, z, at));
                            continue;
                        }
                        _ => {
                            s.reached.insert((x, z), None);
                            continue;
                        }
                    }
                }
            };
            let cell = &mut s.masks[i].2[at];
            if *cell == SAME {
                *cell = INSIDE;
                s.next.extend(beside(x, z, at));
            }
        }
        if s.next.is_empty() && s.waiting.is_empty() {
            if self.shapes.len() >= MAX_SHAPES {
                self.shapes.clear();
            }
            self.shapes.insert(key.clone(), s.shape().map(Rc::new));
        } else {
            self.spread = Some(s);
        }
    }

    // Dims all but the lit patch, or with `outline` draws the line round it.
    fn draw_patch(&self, outline: bool) {
        let Some((_, shape)) = self.lit.as_ref().filter(|_| self.light > 0.0) else { return };
        let ctx = &self.ctx;
        let d = dpr();
        let (w, h) = self.size();
        let b = shape.bounds;
        let (x0, y0) = self.to_screen(b.0 as f64, b.1 as f64);
        let (x1, y1) = self.to_screen(b.2 as f64, b.3 as f64);
        // A patch too small to make out, or to show from under its pin, gets a ring.
        let small = (x1 - x0).max(y1 - y0) < 24.0 * d;
        ctx.save();
        if !outline {
            ctx.set_fill_style_str(&format!("rgba(6,8,13,{:.3})", 0.55 * self.light));
            ctx.fill_rect(0.0, 0.0, w, h);
            let _ = ctx.set_global_composite_operation("destination-out");
            ctx.set_fill_style_str("#000");
        } else {
            ctx.set_global_alpha(self.light);
            ctx.set_line_join("round");
        }
        let unit = if small {
            ctx.begin_path();
            let _ = ctx.arc((x0 + x1) / 2.0, (y0 + y1) / 2.0, 18.0 * d, 0.0, TAU);
            1.0
        } else {
            let (sx, sy) = self.to_screen(shape.origin.0 as f64, shape.origin.1 as f64);
            let _ = ctx.set_transform(self.scale, 0.0, 0.0, self.scale, sx, sy);
            self.scale
        };
        if !outline {
            if small { ctx.fill() } else { ctx.fill_with_path_2d(&shape.path) }
        } else {
            for (color, width) in [("rgba(6,8,13,0.7)", 5.0), ("#ffffff", 2.0)] {
                ctx.set_stroke_style_str(color);
                ctx.set_line_width(width * d / unit);
                if small { ctx.stroke() } else { ctx.stroke_with_path(&shape.path) }
            }
        }
        ctx.restore();
    }

    fn update_scale_bar(&self) {
        let css_per_block = self.scale / dpr();
        let target = 90.0 / css_per_block;
        let p = 10f64.powf(target.log10().floor());
        let nice = [5.0, 2.0, 1.0].iter().map(|m| m * p).find(|v| *v <= target).unwrap_or(p).max(1.0);
        let bar: HtmlElement = element("scale-bar");
        let _ = bar.style().set_property("width", &format!("{}px", (nice * css_per_block).round()));
        let n = nice.round() as i64;
        let text = if n == 1 { "1 block".to_string() } else { format!("{} blocks", grouped(n)) };
        element::<HtmlElement>("scale-text").set_inner_text(&text);
    }

    fn update_titles(&self) {
        let Some(layer) = self.layers.get(self.current) else { return };
        element::<HtmlElement>("server").set_inner_text(&layer.server);
        let label = match self.over_layer() {
            // The depth has its own line further down, and there is no room for both.
            Some((i, _)) => {
                let view = if let View::Slice(..) = layer.view { format!("{} · Caves", layer.dim.name()) } else { layer.label.clone() };
                format!("{} · {} overlay", view, self.layers[i].dim.name())
            }
            None => layer.label.clone(),
        };
        element::<HtmlElement>("dim-label").set_inner_text(&label);
        doc().set_title(&format!("{} · Realm map", layer.server));
    }

    // Shows another map type of this dimension, if it has that: by day or night, or the cave slice
    // nearest a Y, by default the last one seen here.
    fn choose(&mut self, style: &str, night: bool, slice: Option<i64>) {
        let Some(here) = self.layers.get(self.current) else { return };
        let place = (here.server.clone(), here.dim);
        let first = first_view(&self.layers, &place.0, place.1).and_then(|i| self.slice_of(i));
        let slice = slice.or(self.last_slice.get(&place).copied()).or(first).unwrap_or(48);
        let off = |l: &Layer| match l.view {
            View::Day => night as i64,
            View::Night => !night as i64,
            View::Slice(from, _) => (from - slice).abs(),
            _ => 0,
        };
        let best = (0..self.layers.len())
            .filter(|&i| self.layers[i].server == place.0 && self.layers[i].dim == place.1 && self.layers[i].view.style() == style)
            .min_by_key(|&i| off(&self.layers[i]));
        if let Some(best) = best {
            self.set_layer(best);
        }
    }

    fn slice_of(&self, i: usize) -> Option<i64> {
        match self.layers.get(i)?.view {
            View::Slice(from, _) => Some(from),
            _ => None,
        }
    }

    // Notes what the current dimension shows, for coming back to it.
    fn remember_view(&mut self) {
        let Some(here) = self.layers.get(self.current) else { return };
        let (place, view) = ((here.server.clone(), here.dim), here.view);
        match view {
            View::Slice(from, _) => {
                self.last_slice.insert(place.clone(), from);
            }
            View::Day | View::Night => self.night = view == View::Night,
            _ => {}
        }
        self.last_view.insert(place, view);
    }

    // The layer that shows a dimension as it was last seen in this visit, or as it first opens.
    fn layer_of(&self, server: &str, dim: Dim) -> Option<usize> {
        let last = self.last_view.get(&(server.to_string(), dim)).copied();
        last.and_then(|v| self.layers.iter().position(|l| l.server == server && l.dim == dim && l.view == v))
            .or_else(|| first_view(&self.layers, server, dim))
    }

    fn enter(&mut self, server: &str, dim: Dim) {
        if let Some(i) = self.layer_of(server, dim) {
            self.set_layer(i);
        }
    }

    // The layer of the dimension on the other side of the portals, if the map has one, and how many
    // of its blocks one block here stands for.
    fn other_layer(&self) -> Option<(usize, f64)> {
        let here = self.layers.get(self.current)?;
        let dim = match here.dim {
            Dim::Overworld => Dim::Nether,
            Dim::Nether => Dim::Overworld,
            Dim::End => return None,
        };
        Some((self.layer_of(&here.server, dim)?, self.portal_factor(dim)))
    }

    // The same, while it is laid over the map.
    fn over_layer(&self) -> Option<(usize, f64)> {
        self.other_layer().filter(|_| self.over)
    }

    fn set_over(&mut self, on: bool) {
        self.over = on;
        // Settle what the other dimension shows, so more tiles arriving can't change it.
        if let Some((i, _)) = self.over_layer() {
            let l = &self.layers[i];
            self.last_view.insert((l.server.clone(), l.dim), l.view);
        }
        self.update_controls();
        self.update_titles();
        self.refresh_places();
    }

    // The surface on screen that has both a day and a night picture, if any: this dimension's, or
    // else the one laid over it.
    fn surface(&self) -> Option<usize> {
        let other = |i: usize| {
            let l = &self.layers[i];
            let twin = match l.view {
                View::Day => View::Night,
                View::Night => View::Day,
                _ => return false,
            };
            self.layers.iter().any(|o| o.server == l.server && o.dim == l.dim && o.view == twin)
        };
        [Some(self.current), self.over_layer().map(|(i, _)| i)].into_iter().flatten().find(|&i| i < self.layers.len() && other(i))
    }

    fn set_night(&mut self, on: bool) {
        let Some(i) = self.surface() else { return };
        self.night = on;
        if i == self.current {
            self.choose("Surface", on, None);
        } else {
            let place = (self.layers[i].server.clone(), self.layers[i].dim);
            self.last_view.insert(place, if on { View::Night } else { View::Day });
            self.update_controls();
            self.dirty = true;
        }
    }

    // Draws the other dimension over this one, each of its blocks where a portal would put it.
    fn draw_over(&mut self, me: &Rc<RefCell<App>>) {
        let Some((i, factor)) = self.over_layer() else { return };
        let view = (self.cx, self.cz, self.scale);
        (self.cx, self.cz, self.scale) = (view.0 * factor, view.1 * factor, view.2 / factor);
        let caves = matches!(self.layers[i].view, View::Slice(..));
        self.gl.uniform1f(Some(&self.u_rock), if caves { 1.0 } else { 0.0 });
        self.draw_layer(me, i, self.over_alpha, true);
        self.gl.uniform1f(Some(&self.u_rock), 0.0);
        (self.cx, self.cz, self.scale) = view;
    }

    // How many blocks of dimension `to` one block here stands for, by way of a portal.
    fn portal_factor(&self, to: Dim) -> f64 {
        match (self.layers.get(self.current).map(|l| l.dim), to) {
            (Some(Dim::Overworld), Dim::Nether) => 1.0 / 8.0,
            (Some(Dim::Nether), Dim::Overworld) => 8.0,
            _ => 1.0,
        }
    }

    // Switches dimension and keeps to the matching place. A Nether block is drawn 8 times the size
    // of an Overworld one, so each view covers the same land, unless that would be too close to
    // make anything out; coordinates stay the game's own.
    fn switch_dim(&mut self, dim: Dim) {
        let Some((server, from)) = self.layers.get(self.current).map(|l| (l.server.clone(), l.dim)) else { return };
        if dim == from {
            return;
        }
        self.fly = None;
        self.zoom_goal = None;
        let left = [self.cx, self.cz, self.scale];
        let arrived = self.landing(dim);
        // Before entering, which lists the biomes nearest the middle.
        [self.cx, self.cz, self.scale] = arrived;
        self.enter(&server, dim);
        self.switched = Some((from, left, arrived));
        self.dirty = true;
    }

    // The centre and scale that a switch to `dim` arrives at.
    fn landing(&self, dim: Dim) -> [f64; 3] {
        let here = [self.cx, self.cz, self.scale];
        let factor = self.portal_factor(dim);
        match self.switched {
            Some((back, view, arrived)) if back == dim && arrived == here => view,
            _ if factor != 1.0 => {
                // The middle of the uncovered part is what has to stay put, should the zoom hit its limit.
                let middle = self.cx + self.left_inset() / 2.0 / self.scale;
                let closest = if factor < 1.0 { self.scale.max(8.0 * dpr()) } else { MAX_SCALE };
                let scale = (self.scale / factor).min(closest).clamp(MIN_SCALE, MAX_SCALE);
                let (cx, cz) = self.centre_for(middle * factor, self.cz * factor, scale.log2());
                [cx, cz, scale]
            }
            _ => here,
        }
    }

    // Shows the controls for what the current server and dimension have: dimension buttons, map
    // type buttons, the overlay and night switches, and the sliders that go with what is shown.
    // The switches stay put in every view; one with nothing to change is dimmed.
    fn update_controls(&self) {
        let Some(here) = self.layers.get(self.current) else { return };
        let same_server: Vec<&Layer> = self.layers.iter().filter(|l| l.server == here.server).collect();
        let here_too: Vec<&Layer> = same_server.iter().copied().filter(|l| l.dim == here.dim).collect();

        let mut dims: Vec<Dim> = Vec::new();
        for l in &same_server {
            if !dims.contains(&l.dim) {
                dims.push(l.dim);
            }
        }
        dims.sort_by_key(|d| *d as u8);
        segmented("dims", dims.iter().map(|d| (d.name().to_string(), *d == here.dim)).collect());

        let other = self.other_layer().map(|(i, _)| &self.layers[i]);
        let name = other.map(|l| format!(" {}", l.dim.name())).unwrap_or_default();
        element::<HtmlElement>("over-name").set_text_content(Some(&name));
        let has_other = dims.len() > 1;
        element::<HtmlElement>("over-row").set_hidden(!has_other);
        switch("over", &format!("Overlay{}", name), other.is_some(), match other {
            Some(_) => "Draws it where portals would lead, 8 Overworld blocks to 1 Nether block",
            None => "Only the Overworld and the Nether can be laid over each other",
        });
        open_slide("over-slide", other.is_some() && self.over);
        if let Some(l) = other {
            element::<HtmlElement>("over-view").set_text_content(Some(&format!("Showing {}", l.label)));
        }

        let mut styles: Vec<&str> = Vec::new();
        for l in &here_too {
            if !styles.contains(&l.view.style()) {
                styles.push(l.view.style());
            }
        }
        let order = ["Surface", "Topo", "Biomes", "Caves"];
        styles.sort_by_key(|s| order.iter().position(|o| o == s));
        segmented("styles", styles.iter().map(|s| (s.to_string(), *s == here.view.style())).collect());

        let has_night = same_server.iter().any(|l| l.view == View::Night);
        element::<HtmlElement>("night-row").set_hidden(!has_night);
        element::<HtmlElement>("switches").set_hidden(!has_other && !has_night);
        let can = self.surface().is_some();
        switch("night", "Night", can, if can { "Night (N)" } else { "Night only changes the Surface view" });
        element::<HtmlInputElement>("night").set_checked(self.night);

        let slices = self.slices();
        let depth: HtmlInputElement = element("depth");
        if let View::Slice(from, to) = here.view {
            // With one slice saved so far, the slider shows where depth will be, but can't move.
            open_slide("depth-slide", true);
            depth.set_disabled(slices.len() < 2);
            depth.set_max(&(slices.len().saturating_sub(1)).to_string());
            depth.set_value(&slices.iter().position(|&s| s == (from, to)).unwrap_or(0).to_string());
            let _ = depth.set_attribute("aria-valuetext", &slice_text((from, to)));
            element::<HtmlElement>("depth-text").set_inner_text(&slice_text((from, to)));
        } else {
            open_slide("depth-slide", false);
        }

        let servers: HtmlSelectElement = element("server-select");
        servers.set_value(&here.server);
    }

    // The cave slices of the current server and dimension, from the deepest up.
    fn slices(&self) -> Vec<(i64, i64)> {
        let Some(here) = self.layers.get(self.current) else { return Vec::new() };
        let mut out: Vec<(i64, i64)> = self
            .layers
            .iter()
            .filter(|l| l.server == here.server && l.dim == here.dim)
            .filter_map(|l| match l.view {
                View::Slice(from, to) => Some((from, to)),
                _ => None,
            })
            .collect();
        out.sort();
        out
    }

    // One slice up (+1) or down (-1), in the caves.
    fn step_depth(&mut self, by: i64) {
        let Some(View::Slice(from, to)) = self.layers.get(self.current).map(|l| l.view) else { return };
        let slices = self.slices();
        let Some(at) = slices.iter().position(|&s| s == (from, to)) else { return };
        let next = (at as i64 + by).clamp(0, slices.len() as i64 - 1) as usize;
        self.choose("Caves", false, Some(slices[next].0));
    }

    fn set_layer(&mut self, i: usize) {
        if i >= self.layers.len() || i == self.current {
            return;
        }
        // Views of the same land fade into each other. Another dimension is another place, so
        // nothing of the old one stays.
        let same = |a: &Layer, b: &Layer| a.server == b.server && a.dim == b.dim;
        let fades = self.layers.get(self.current).is_some_and(|l| same(l, &self.layers[i]));
        self.fading_from = fades.then(|| (self.current, now()));
        self.current = i;
        self.remember_view();
        self.update_controls();
        self.update_titles();
        self.refresh_places();
    }

    fn render(&mut self, me: &Rc<RefCell<App>>) {
        // Keep the canvases at the element's size in device pixels. Measure the container, not
        // the canvas, so the canvas's own size can't feed back into it.
        let d = dpr();
        let (pw, ph) = match self.canvas.parent_element() {
            Some(p) => (p.client_width(), p.client_height()),
            None => (self.canvas.client_width(), self.canvas.client_height()),
        };
        let cw = ((pw.max(1) as f64) * d).round().min(8192.0) as u32;
        let ch = ((ph.max(1) as f64) * d).round().min(8192.0) as u32;
        if cw != self.canvas.width() || ch != self.canvas.height() {
            self.canvas.set_width(cw);
            self.canvas.set_height(ch);
            self.overlay.set_width(cw);
            self.overlay.set_height(ch);
            self.dirty = true;
        }
        // A place that nobody has been to, such as in an old link, isn't where to start.
        if self.frame == 0 && pw > 1 && !self.land_in_view() {
            self.fit_pending = true;
        }
        if self.fit_pending && pw > 1 {
            self.fit_pending = false;
            if let Some((x, z, s)) = self.fit_view() {
                self.cx = x;
                self.cz = z;
                self.scale = 2f64.powf(s);
            }
            self.dirty = true;
        }
        if let Some(f) = &self.fly {
            let t = ((now() - f.start) / FLY_MS).min(1.0);
            let e = ease(t);
            self.cx = f.from.0 + (f.to.0 - f.from.0) * e;
            self.cz = f.from.1 + (f.to.1 - f.from.1) * e;
            self.scale = 2f64.powf(f.from.2 + (f.to.2 - f.from.2) * e);
            if t >= 1.0 {
                self.fly = None;
            }
            self.dirty = true;
        }
        if let Some((goal, sx, sy)) = self.zoom_goal {
            let cur = self.scale.log2();
            let gap = goal - cur;
            let next = if gap.abs() < 0.004 { goal } else { cur + gap * 0.3 };
            self.zoom_at(sx, sy, 2f64.powf(next - cur));
            if next == goal {
                self.zoom_goal = None;
            }
        }
        self.light_patch(me);
        let fading = match self.fading_from {
            Some((_, start)) => now() - start < FADE_MS,
            None => false,
        };
        let t = now();
        let moving = self.players.values().any(|p| !p.still(t));
        if !self.dirty && self.fading_from.is_none() && (moving || self.players_moved) {
            self.players_moved = moving;
            self.players.retain(|_, p| p.alpha(t) > 0.0 || p.gone_at.is_none());
            self.draw_overlay();
            self.place_popup();
            return;
        }
        self.players_moved = moving;
        // A fade that just ended needs one more frame, without the old layer.
        if !self.dirty && self.fading_from.is_none() {
            if self.drawn_at.is_some_and(|at| now() - at >= SETTLE_MS) {
                self.drawn_at = None;
                self.save_hash();
                self.load_ahead(me);
            }
            return;
        }
        self.dirty = false;
        self.frame += 1;
        let gl = self.gl.clone();
        gl.viewport(0, 0, cw as i32, ch as i32);
        gl.clear_color(0.047, 0.055, 0.075, 1.0);
        gl.clear(GL::COLOR_BUFFER_BIT);
        if !self.layers.is_empty() {
            match self.fading_from {
                Some((from, start)) if fading => {
                    let t = ((now() - start) / FADE_MS).clamp(0.0, 1.0);
                    self.draw_layer(me, from, 1.0, false);
                    self.draw_layer(me, self.current, ease(t), true);
                }
                _ => {
                    self.fading_from = None;
                    self.draw_layer(me, self.current, 1.0, true);
                }
            }
            self.draw_over(me);
        }
        let lost = !self.layers.is_empty() && self.fly.is_none() && !self.over && !self.land_in_view();
        element::<HtmlElement>("nowhere").set_hidden(!lost);
        self.draw_overlay();
        self.place_popup();
        self.update_scale_bar();
        let loading = self.textures.values().any(|t| matches!(t.state, TexState::Loading));
        if loading != self.loading_shown {
            self.loading_shown = loading;
            element::<Element>("progress").set_class_name(if loading { "on" } else { "" });
        }
        self.evict();
        self.drawn_at = Some(now());
    }

    fn save_hash(&mut self) {
        // Of an empty map there is no place to keep.
        if self.layers.is_empty() {
            return;
        }
        // Where the middle of the map is, for a new waypoint (web/account.js).
        if let (Some(stage), Some(layer)) = (doc().get_element_by_id("stage"), self.layers.get(self.current)) {
            let _ = stage.set_attribute("data-x", &format!("{:.0}", self.cx.floor()));
            let _ = stage.set_attribute("data-z", &format!("{:.0}", self.cz.floor()));
            let _ = stage.set_attribute("data-dim", dim_id(layer.dim));
        }
        // The view and the place in its own dimension's blocks, so that a link opens just this.
        let Some(layer) = self.layers.get(self.current) else { return };
        let view = layer.link_name().replace("/caves/", "/caves/y");
        let hash = format!("#{}/{:.0},{:.0},{:.2}", view, self.cx, self.cz, self.scale.log2());
        if hash != self.last_hash {
            let _ = window().history().and_then(|h| h.replace_state_with_url(&JsValue::NULL, "", Some(&hash)));
            self.last_hash = hash;
            self.render_biomes();
        }
    }
}

fn listen<E: wasm_bindgen::convert::FromWasmAbi + 'static>(target: &web_sys::EventTarget, kind: &str, passive: bool, f: impl FnMut(E) + 'static) {
    let closure = Closure::<dyn FnMut(E)>::new(f);
    let options = AddEventListenerOptions::new();
    options.set_passive(passive);
    let _ = target.add_event_listener_with_callback_and_add_event_listener_options(kind, closure.as_ref().unchecked_ref(), &options);
    closure.forget();
}

fn on_click(id: &str, f: impl FnMut(web_sys::MouseEvent) + 'static) {
    let target: web_sys::EventTarget = element::<Element>(id).into();
    listen(&target, "click", true, f);
}

// On a phone an open list covers the map, so fold it away to show what was picked.
fn fold_on_phones(id: &str) {
    if window().inner_width().ok().and_then(|w| w.as_f64()).unwrap_or(1000.0) > 640.0 {
        return;
    }
    let list: Element = element(id);
    let classes = list.class_name();
    if !classes.split_whitespace().any(|c| c == "collapsed") {
        list.set_class_name(&format!("{} collapsed", classes));
    }
    let _ = element::<Element>(&format!("{}-toggle", id)).set_attribute("aria-expanded", "false");
}

// The element under an event that carries `attribute`, if any.
fn target_with(e: &web_sys::Event, attribute: &str) -> Option<Element> {
    e.target()?.dyn_into::<Element>().ok()?.closest(&format!("[{}]", attribute)).ok().flatten()
}

// The listed patch under an event: which of App::biomes it is in, and the block in it.
fn patch_with(e: &web_sys::Event) -> Option<(usize, i64, i64)> {
    let button = target_with(e, "data-at")?;
    let (area, at) = (button.get_attribute("data-area")?, button.get_attribute("data-at")?);
    let (x, z) = at.split_once(',')?;
    Some((area.split_once(',')?.0.parse().ok()?, x.parse().ok()?, z.parse().ok()?))
}

fn start_loop(app: Rc<RefCell<App>>) {
    let next: Rc<RefCell<Option<Closure<dyn FnMut()>>>> = Rc::new(RefCell::new(None));
    let first = next.clone();
    *first.borrow_mut() = Some(Closure::new(move || {
        app.borrow_mut().render(&app);
        if let Some(f) = next.borrow().as_ref() {
            let _ = window().request_animation_frame(f.as_ref().unchecked_ref());
        }
    }));
    let borrowed = first.borrow();
    if let Some(f) = borrowed.as_ref() {
        let _ = window().request_animation_frame(f.as_ref().unchecked_ref());
    }
}

#[wasm_bindgen(start)]
pub async fn start() -> Result<(), JsValue> {
    let canvas: HtmlCanvasElement = element("map");
    let overlay: HtmlCanvasElement = element("overlay");
    let gl: GL = canvas
        .get_context("webgl2")?
        .ok_or("this browser has no WebGL2")?
        .dyn_into()?;
    let ctx: CanvasRenderingContext2d = overlay.get_context("2d")?.ok_or("no 2D canvas")?.dyn_into()?;

    let prog = program(&gl).map_err(|e| JsValue::from_str(&e))?;
    gl.use_program(Some(&prog));
    let vao = gl.create_vertex_array().ok_or("no vertex array")?;
    gl.bind_vertex_array(Some(&vao));
    let buffer = gl.create_buffer().ok_or("no buffer")?;
    gl.bind_buffer(GL::ARRAY_BUFFER, Some(&buffer));
    let corners: [f32; 8] = [0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];
    gl.buffer_data_with_array_buffer_view(GL::ARRAY_BUFFER, &js_sys::Float32Array::from(&corners[..]), GL::STATIC_DRAW);
    gl.enable_vertex_attrib_array(0);
    gl.vertex_attrib_pointer_with_i32(0, 2, GL::FLOAT, false, 0, 0);
    gl.enable(GL::BLEND);
    // The map itself stays opaque under anything see-through drawn on it.
    gl.blend_func_separate(GL::SRC_ALPHA, GL::ONE_MINUS_SRC_ALPHA, GL::ONE, GL::ONE_MINUS_SRC_ALPHA);
    gl.uniform1i(gl.get_uniform_location(&prog, "tile").as_ref(), 0);

    let (layers, biomes, config) = fetch_all().await;
    let mut layers: Vec<Layer> = layers.into_iter().map(Layer::new).collect();
    layers.sort_by(|a, b| (&a.server, a.dim as u8, &a.label).cmp(&(&b.server, b.dim as u8, &b.label)));

    let hash = parse_hash(&window().location().hash().unwrap_or_default());
    let current = opening_layer(&layers, None, hash.as_ref().and_then(|h| h.3.as_deref()));

    // The server menu, shown only when there is more than one.
    let select: HtmlSelectElement = element("server-select");
    let mut servers: Vec<String> = Vec::new();
    for l in &layers {
        if !servers.contains(&l.server) {
            servers.push(l.server.clone());
        }
    }
    for server in &servers {
        let option = HtmlOptionElement::new_with_text_and_value(server, server)?;
        select.append_child(&option)?;
    }
    element::<HtmlElement>("server-pick").set_hidden(servers.len() < 2);
    let empty: HtmlElement = element("empty");
    empty.set_hidden(!layers.is_empty());
    element::<HtmlElement>("views").set_hidden(layers.is_empty());
    if layers.is_empty() {
        element::<HtmlElement>("dim-label").set_inner_text("Nothing explored yet");
    }

    let app = Rc::new(RefCell::new(App {
        canvas: canvas.clone(),
        overlay,
        ctx,
        gl: gl.clone(),
        u_rect: gl.get_uniform_location(&prog, "rect").ok_or("no rect")?,
        u_uv: gl.get_uniform_location(&prog, "uv").ok_or("no uv")?,
        u_alpha: gl.get_uniform_location(&prog, "alpha").ok_or("no alpha")?,
        u_rock: gl.get_uniform_location(&prog, "rock").ok_or("no rock")?,
        layers,
        current,
        fading_from: None,
        over: false,
        over_alpha: 0.5,
        night: false,
        cx: hash.as_ref().map(|h| h.0).unwrap_or(0.0),
        cz: hash.as_ref().map(|h| h.1).unwrap_or(0.0),
        scale: hash.as_ref().map(|h| 2f64.powf(h.2)).unwrap_or(0.25),
        textures: HashMap::new(),
        versions: HashMap::new(),
        tiles_base: config.tiles.trim_end_matches('/').to_string(),
        frame: 0,
        dirty: true,
        drawn_at: None,
        pointers: Vec::new(),
        moved: 0.0,
        pinch: None,
        fly: None,
        zoom_goal: None,
        fit_pending: hash.is_none(),
        reloading: false,
        show_waypoints: true,
        waypoints: Vec::new(),
        show_grid: true,
        places: Vec::new(),
        markers: Vec::new(),
        hovered: None,
        selected: None,
        search: String::new(),
        biomes,
        pinned_in: 0,
        cells: HashMap::new(),
        pointed: Rc::new(Pointed::default()),
        wanted: None,
        wanted_since: 0.0,
        spread: None,
        shapes: HashMap::new(),
        lit: None,
        light: 0.0,
        lit_at: 0.0,
        pointer: None,
        biome_search: String::new(),
        biome_limit: PATCHES,
        listed_at: None,
        last_hash: String::new(),
        last_view: HashMap::new(),
        last_slice: HashMap::new(),
        switched: None,
        players: HashMap::new(),
        faces: HashMap::new(),
        players_moved: false,
        loading_shown: false,
        track: Track::default(),
        track_at: f64::INFINITY,
        track_hover: None,
    }));
    let few = app.borrow().few();
    for key in few {
        if let Some(region) = fetch_region(&key).await {
            app.borrow_mut().cells.insert(key, Region::Known(region));
        }
    }
    {
        let mut a = app.borrow_mut();
        a.remember_view();
        a.update_controls();
        a.update_titles();
        a.refresh_places();
    }

    let target: &web_sys::EventTarget = canvas.as_ref();
    {
        let app = app.clone();
        listen(target, "wheel", false, move |e: WheelEvent| {
            e.prevent_default();
            let d = dpr();
            let delta = match e.delta_mode() {
                1 => e.delta_y() * 16.0,
                2 => e.delta_y() * 400.0,
                _ => e.delta_y(),
            };
            // Trackpad pinches arrive as wheel events with ctrl held, in small steps.
            let rate = if e.ctrl_key() { 0.012 } else { 0.0022 };
            app.borrow_mut().zoom_by(-delta * rate, e.offset_x() as f64 * d, e.offset_y() as f64 * d);
        });
    }
    {
        let app = app.clone();
        let canvas = canvas.clone();
        listen(target, "pointerdown", true, move |e: PointerEvent| {
            let _ = canvas.set_pointer_capture(e.pointer_id());
            let d = dpr();
            let mut a = app.borrow_mut();
            let id = e.pointer_id();
            a.pointers.retain(|p| p.0 != id);
            a.pointers.push((id, e.offset_x() as f64 * d, e.offset_y() as f64 * d));
            // A tap has no hovering before it, so this is when a phone's readout moves.
            a.show_cursor(&app, e.offset_x() as f64 * d, e.offset_y() as f64 * d);
            a.pinch = None;
            a.fly = None;
            a.zoom_goal = None;
            // A second finger makes this a pinch, never a click.
            a.moved = if a.pointers.len() == 1 { 0.0 } else { f64::INFINITY };
        });
    }
    {
        let app = app.clone();
        listen(target, "pointermove", true, move |e: PointerEvent| {
            let d = dpr();
            let (sx, sy) = (e.offset_x() as f64 * d, e.offset_y() as f64 * d);
            let mut a = app.borrow_mut();
            let id = e.pointer_id();
            if let Some(k) = a.pointers.iter().position(|p| p.0 == id) {
                let (_, px, py) = a.pointers[k];
                a.pointers[k] = (id, sx, sy);
                if a.pointers.len() == 1 {
                    let scale = a.scale;
                    a.cx -= (sx - px) / scale;
                    a.cz -= (sy - py) / scale;
                    a.moved += (sx - px).abs() + (sy - py).abs();
                    a.track_hover = None;
                    a.dirty = true;
                } else {
                    let (_, x0, y0) = a.pointers[0];
                    let (_, x1, y1) = a.pointers[1];
                    let (mx, my) = ((x0 + x1) / 2.0, (y0 + y1) / 2.0);
                    let spread = ((x1 - x0).powi(2) + (y1 - y0).powi(2)).sqrt().max(1.0);
                    if let Some((lx, ly, ls)) = a.pinch {
                        let scale = a.scale;
                        a.cx -= (mx - lx) / scale;
                        a.cz -= (my - ly) / scale;
                        a.zoom_at(mx, my, spread / ls);
                    }
                    a.pinch = Some((mx, my, spread));
                }
            } else {
                a.hover(sx, sy);
            }
            a.show_cursor(&app, sx, sy);
        });
    }
    for kind in ["pointerup", "pointercancel"] {
        let app = app.clone();
        listen(target, kind, true, move |e: PointerEvent| {
            let d = dpr();
            let mut a = app.borrow_mut();
            let id = e.pointer_id();
            let was = a.pointers.len();
            a.pointers.retain(|p| p.0 != id);
            a.pinch = None;
            if was == 1 && a.pointers.is_empty() && a.moved < CLICK_SLOP * d && e.type_() == "pointerup" {
                let (sx, sy) = (e.offset_x() as f64 * d, e.offset_y() as f64 * d);
                let hit = a.hit(sx, sy);
                if hit.is_some() || !a.seek_track(sx, sy) {
                    a.select(hit);
                }
            }
            if !a.pointers.is_empty() {
                a.moved = f64::INFINITY;
            }
        });
    }
    {
        let app = app.clone();
        listen(target, "pointerleave", true, move |_: PointerEvent| {
            let mut a = app.borrow_mut();
            if a.pointers.is_empty() && (a.hovered.is_some() || a.track_hover.is_some()) {
                a.hovered = None;
                a.track_hover = None;
                a.dirty = true;
            }
        });
    }
    {
        let app = app.clone();
        listen(target, "dblclick", true, move |e: web_sys::MouseEvent| {
            let d = dpr();
            app.borrow_mut().zoom_by(1.0, e.offset_x() as f64 * d, e.offset_y() as f64 * d);
        });
    }
    {
        let app = app.clone();
        let target: web_sys::EventTarget = doc().into();
        listen(&target, "keydown", true, move |e: KeyboardEvent| {
            let typing = doc()
                .active_element()
                .and_then(|el| el.matches("select, textarea, input:not([type=checkbox])").ok())
                .unwrap_or(false);
            if typing || e.ctrl_key() || e.meta_key() || e.alt_key() {
                return;
            }
            let mut a = app.borrow_mut();
            let (w, h) = a.size();
            let step = 120.0 * dpr() / a.scale;
            match e.key().as_str() {
                "+" | "=" => a.zoom_by(0.5, w / 2.0, h / 2.0),
                "-" | "_" => a.zoom_by(-0.5, w / 2.0, h / 2.0),
                "ArrowLeft" => a.cx -= step,
                "ArrowRight" => a.cx += step,
                "ArrowUp" => a.cz -= step,
                "ArrowDown" => a.cz += step,
                "0" => {
                    if let Some((x, z, s)) = a.fit_view() {
                        a.fly_to(x, z, s);
                    }
                }
                "Escape" => a.select(None),
                "n" | "N" => {
                    let night = a.night;
                    a.set_night(!night);
                }
                "[" => a.step_depth(-1),
                "]" => a.step_depth(1),
                _ => return,
            }
            a.dirty = true;
        });
    }
    {
        let app = app.clone();
        on_click("zoom-in", move |_| {
            let mut a = app.borrow_mut();
            let (w, h) = a.size();
            a.zoom_by(1.0, w / 2.0, h / 2.0);
        });
    }
    {
        let app = app.clone();
        on_click("zoom-out", move |_| {
            let mut a = app.borrow_mut();
            let (w, h) = a.size();
            a.zoom_by(-1.0, w / 2.0, h / 2.0);
        });
    }
    for id in ["fit", "back"] {
        let app = app.clone();
        on_click(id, move |_| {
            let mut a = app.borrow_mut();
            if let Some((x, z, s)) = a.fit_view() {
                a.fly_to(x, z, s);
            }
        });
    }
    {
        // A place in the list: fly there and open its popup.
        let app = app.clone();
        on_click("place-list", move |e| {
            let Some(button) = target_with(&e, "data-i") else { return };
            let Some(i) = button.get_attribute("data-i").and_then(|v| v.parse::<usize>().ok()) else { return };
            let mut a = app.borrow_mut();
            let Some(p) = a.places.get(i).cloned() else { return };
            fold_on_phones("places");
            let goal = a.scale.log2().max(0.0);
            let (x, z) = a.centre_for(p.at.0, p.at.1, goal);
            a.fly_to(x, z, goal);
            a.select(Some(i));
        });
    }
    {
        let app = app.clone();
        on_click("info", move |e| {
            if target_with(&e, "data-close").is_some() {
                app.borrow_mut().select(None);
                return;
            }
            let Some(button) = target_with(&e, "data-copy") else { return };
            copy_to_clipboard(&button.get_attribute("data-copy").unwrap_or_default());
            button.set_class_name("copy done");
            let restore = Closure::once_into_js(move || {
                button.set_class_name("copy");
            });
            let _ = window().set_timeout_with_callback_and_timeout_and_arguments_0(restore.unchecked_ref(), 1200);
        });
    }
    {
        let app = app.clone();
        let input: HtmlInputElement = element("search");
        let i2 = input.clone();
        let target: &web_sys::EventTarget = input.as_ref();
        listen(target, "input", true, move |_: web_sys::Event| {
            let mut a = app.borrow_mut();
            a.search = i2.value();
            a.render_list();
        });
    }
    {
        let app = app.clone();
        let s = select.clone();
        let target: &web_sys::EventTarget = select.as_ref();
        listen(target, "change", true, move |_: web_sys::Event| {
            let mut a = app.borrow_mut();
            let server = s.value();
            // The same dimension there, or else the first it has.
            let here = a.layers.get(a.current).map(|l| l.dim);
            let dims = here.into_iter().chain([Dim::Overworld, Dim::Nether, Dim::End]);
            let dim = dims.into_iter().find(|&d| a.layers.iter().any(|l| l.server == server && l.dim == d));
            if let Some(dim) = dim {
                a.enter(&server, dim);
            }
            let _ = s.blur();
        });
    }
    {
        let app = app.clone();
        let input: HtmlInputElement = element("over");
        let i2 = input.clone();
        let target: &web_sys::EventTarget = input.as_ref();
        listen(target, "change", true, move |_: web_sys::Event| {
            let mut a = app.borrow_mut();
            a.set_over(i2.checked());
            if let Some((sx, sy)) = a.pointer {
                a.show_cursor(&app, sx, sy);
            }
        });
    }
    {
        let app = app.clone();
        let input: HtmlInputElement = element("over-alpha");
        let i2 = input.clone();
        let target: &web_sys::EventTarget = input.as_ref();
        listen(target, "input", true, move |_: web_sys::Event| {
            let mut a = app.borrow_mut();
            let percent = i2.value().parse::<f64>().unwrap_or(50.0);
            a.over_alpha = percent / 100.0;
            let text = format!("{}%", percent);
            element::<Element>("over-text").set_text_content(Some(&text));
            let _ = i2.set_attribute("aria-valuetext", &text);
            a.dirty = true;
        });
    }
    for id in ["dims", "styles"] {
        let app = app.clone();
        let row: HtmlElement = element(id);
        let target: &web_sys::EventTarget = row.as_ref();
        listen(target, "click", true, move |e: web_sys::Event| {
            let Some(button) = e
                .target()
                .and_then(|t| t.dyn_into::<Element>().ok())
                .and_then(|t| t.closest("button[data-value]").ok().flatten())
            else {
                return;
            };
            let value = button.get_attribute("data-value").unwrap_or_default();
            let mut a = app.borrow_mut();
            if id == "dims" {
                if let Some(dim) = [Dim::Overworld, Dim::Nether, Dim::End].into_iter().find(|d| d.name() == value) {
                    a.switch_dim(dim);
                    // The readout still gives the old dimension's block and biome.
                    if let Some((sx, sy)) = a.pointer {
                        a.show_cursor(&app, sx, sy);
                    }
                }
            } else {
                let night = a.night;
                a.choose(&value, night, None);
            }
        });
    }
    {
        let app = app.clone();
        let input: HtmlInputElement = element("night");
        let i2 = input.clone();
        let target: &web_sys::EventTarget = input.as_ref();
        listen(target, "change", true, move |_: web_sys::Event| {
            app.borrow_mut().set_night(i2.checked());
        });
    }
    {
        let app = app.clone();
        let input: HtmlInputElement = element("depth");
        let i2 = input.clone();
        let target: &web_sys::EventTarget = input.as_ref();
        listen(target, "input", true, move |_: web_sys::Event| {
            let mut a = app.borrow_mut();
            let slices = a.slices();
            if let Some(&(n, _)) = i2.value().parse::<usize>().ok().and_then(|k| slices.get(k)) {
                a.choose("Caves", false, Some(n));
            }
        });
    }
    {
        // Someone edited or pasted a #x,z,zoom address, perhaps with a view, into this page.
        let app = app.clone();
        let target: web_sys::EventTarget = window().into();
        // The History panel (web/history.js) leaves its path, the slider's time and a place to go
        // to on the overlay, and says so with an event.
        let overlay: web_sys::EventTarget = element::<Element>("overlay").into();
        let a2 = app.clone();
        listen(&overlay, "track", true, move |_: web_sys::Event| {
            let mut a = a2.borrow_mut();
            let el: Element = element("overlay");
            a.track = el.get_attribute("data-track").and_then(|t| serde_json::from_str(&t).ok()).unwrap_or_default();
            a.track_at = el.get_attribute("data-track-at").and_then(|t| t.parse().ok()).unwrap_or(f64::INFINITY);
            if a.track.follow {
                a.follow_track();
            }
            a.dirty = true;
        });
        let a2 = app.clone();
        listen(&overlay, "goto", true, move |_: web_sys::Event| {
            let mut a = a2.borrow_mut();
            // The label was where the path was on screen.
            a.track_hover = None;
            let el: Element = element("overlay");
            let to = el.get_attribute("data-goto").unwrap_or_default();
            let parts: Vec<&str> = to.split(',').collect();
            if let [dim, x, z] = parts[..] {
                if let (Ok(x), Ok(z)) = (x.parse::<f64>(), z.parse::<f64>()) {
                    let want = dimension_of(dim);
                    a.switch_dim(want);
                    // A dimension without land on the map stays put; then the matching place here.
                    let factor = match (a.layers.get(a.current).map(|l| l.dim), want) {
                        (Some(Dim::Overworld), Dim::Nether) => 8.0,
                        (Some(Dim::Nether), Dim::Overworld) => 1.0 / 8.0,
                        _ => 1.0,
                    };
                    let log_scale = a.scale.log2().max(1.0);
                    let (cx, cz) = a.centre_for((x + 0.5) * factor, (z + 0.5) * factor, log_scale);
                    a.fly_to(cx, cz, log_scale);
                }
            }
        });
        listen(&target, "hashchange", true, move |_: web_sys::Event| {
            let hash = window().location().hash().unwrap_or_default();
            let mut a = app.borrow_mut();
            // Written again once there, without any view it named.
            a.last_hash.clear();
            if let Some((x, z, s, view)) = parse_hash(&hash) {
                let server = a.layers.get(a.current).map(|l| l.server.clone());
                let layer = opening_layer(&a.layers, server.as_deref(), view.as_deref());
                a.set_layer(layer);
                a.fly_to(x, z, s);
            }
        });
    }
    for id in ["show-waypoints", "show-grid"] {
        let app = app.clone();
        let input: HtmlInputElement = element(id);
        let i2 = input.clone();
        let target: &web_sys::EventTarget = input.as_ref();
        listen(target, "change", true, move |_: web_sys::Event| {
            let mut a = app.borrow_mut();
            let on = i2.checked();
            if id == "show-waypoints" {
                a.show_waypoints = on;
                a.refresh_places();
            } else {
                a.show_grid = on;
            }
            a.dirty = true;
        });
    }

    {
        let app = app.clone();
        on_click("biome-list", move |e| {
            if target_with(&e, "data-more").is_some() {
                app.borrow_mut().more_biomes();
                return;
            }
            let Some(button) = target_with(&e, "data-area") else { return };
            let Some(i) = button.get_attribute("data-area").and_then(|v| {
                let (b, i) = v.split_once(',')?;
                Some((b.parse::<usize>().ok()?, i.parse::<usize>().ok()?))
            }) else { return };
            fold_on_phones("biomes");
            let mut a = app.borrow_mut();
            // The popup's patch is the one to light up now, not what the list moves under the pointer.
            a.pointed.over.set(None);
            a.pointed.focused.set(None);
            a.pointed.held.set(true);
            a.show_area(i);
        });
    }
    {
        // Pointing at a listed patch, or reaching it with the keyboard, lights it up on the map. A
        // finger only scrolls the list; tapping lights up the patch along with its popup.
        let target: web_sys::EventTarget = element::<Element>("biome-list").into();
        for kind in ["pointerover", "pointermove", "pointerleave"] {
            let pointed = app.borrow().pointed.clone();
            listen(&target, kind, true, move |e: PointerEvent| {
                if e.pointer_type() == "touch" {
                    return;
                }
                if kind == "pointermove" {
                    pointed.held.set(false);
                }
                if kind == "pointerleave" {
                    pointed.over.set(None);
                } else if !pointed.held.get() {
                    pointed.over.set(patch_with(&e));
                }
            });
        }
        for kind in ["focusin", "focusout"] {
            let pointed = app.borrow().pointed.clone();
            listen(&target, kind, true, move |e: web_sys::Event| {
                let by_key = kind == "focusin"
                    && target_with(&e, "data-at").and_then(|b| b.matches(":focus-visible").ok()).unwrap_or(false);
                pointed.focused.set(if by_key { patch_with(&e) } else { None });
            });
        }
    }
    {
        let app = app.clone();
        let input: HtmlInputElement = element("biome-search");
        let i2 = input.clone();
        let target: &web_sys::EventTarget = input.as_ref();
        listen(target, "input", true, move |_: web_sys::Event| {
            let mut a = app.borrow_mut();
            a.biome_search = i2.value();
            a.biome_limit = PATCHES;
            a.listed_at = None;
            a.render_biomes();
        });
    }

    listen_live(&app);
    {
        let app = app.clone();
        wasm_bindgen_futures::spawn_local(async move {
            let Some(list) = fetch_text("/api/waypoints").await.and_then(|t| serde_json::from_str::<Vec<Waypoint>>(&t).ok()) else { return };
            let mut a = app.borrow_mut();
            a.waypoints = list;
            a.refresh_places();
        });
    }
    start_loop(app);
    Ok(())
}

// Puts a loaded picture in a new texture.
fn upload(gl: &GL, image: &HtmlImageElement) -> Option<WebGlTexture> {
    let texture = gl.create_texture()?;
    gl.bind_texture(GL::TEXTURE_2D, Some(&texture));
    if gl
        .tex_image_2d_with_u32_and_u32_and_html_image_element(GL::TEXTURE_2D, 0, GL::RGBA as i32, GL::RGBA, GL::UNSIGNED_BYTE, image)
        .is_err()
    {
        gl.delete_texture(Some(&texture));
        return None;
    }
    gl.generate_mipmap(GL::TEXTURE_2D);
    gl.tex_parameteri(GL::TEXTURE_2D, GL::TEXTURE_MIN_FILTER, GL::LINEAR_MIPMAP_LINEAR as i32);
    // Blocks stay square and sharp when zoomed in.
    gl.tex_parameteri(GL::TEXTURE_2D, GL::TEXTURE_MAG_FILTER, GL::NEAREST as i32);
    gl.tex_parameteri(GL::TEXTURE_2D, GL::TEXTURE_WRAP_S, GL::CLAMP_TO_EDGE as i32);
    gl.tex_parameteri(GL::TEXTURE_2D, GL::TEXTURE_WRAP_T, GL::CLAMP_TO_EDGE as i32);
    Some(texture)
}

// Listens to the server's stream of changes. The browser reconnects by itself if it drops.
fn listen_live(app: &Rc<RefCell<App>>) {
    let Ok(source) = web_sys::EventSource::new("/api/events") else { return };
    let on_tile = {
        let app = app.clone();
        Closure::<dyn FnMut(web_sys::MessageEvent)>::new(move |e: web_sys::MessageEvent| {
            let Some(text) = e.data().as_string() else { return };
            let Ok(event) = serde_json::from_str::<TileEvent>(&text) else { return };
            let me = app.clone();
            app.borrow_mut().tile_changed(&me, event);
        })
    };
    let _ = source.add_event_listener_with_callback("tile", on_tile.as_ref().unchecked_ref());
    on_tile.forget();
    // A line just recorded in someone's location history: web/history.js takes it from the overlay.
    let on_history = Closure::<dyn FnMut(web_sys::MessageEvent)>::new(move |e: web_sys::MessageEvent| {
        let Some(text) = e.data().as_string() else { return };
        let el: Element = element("overlay");
        let _ = el.set_attribute("data-history", &text);
        if let Ok(event) = web_sys::Event::new("history") {
            let _ = el.dispatch_event(&event);
        }
    });
    let _ = source.add_event_listener_with_callback("history", on_history.as_ref().unchecked_ref());
    on_history.forget();
    let on_biomes = {
        let app = app.clone();
        Closure::<dyn FnMut(web_sys::MessageEvent)>::new(move |_: web_sys::MessageEvent| {
            let app = app.clone();
            wasm_bindgen_futures::spawn_local(async move {
                let Some(biomes) = fetch_text("/api/biomes").await.and_then(|t| serde_json::from_str(&t).ok()) else { return };
                let mut a = app.borrow_mut();
                let pinned = a.biomes.get(a.pinned_in).map(|b| b.path.clone());
                a.biomes = biomes;
                a.pinned_in = a.biomes.iter().position(|b| Some(&b.path) == pinned.as_ref()).unwrap_or(usize::MAX);
                // Regions are fetched again when next pointed at.
                a.cells.clear();
                a.spread = None;
                a.shapes.clear();
                a.listed_at = None;
                a.render_biomes();
                for key in a.few() {
                    a.ask_region(&app, &key);
                }
            });
        })
    };
    let _ = source.add_event_listener_with_callback("biomes", on_biomes.as_ref().unchecked_ref());
    on_biomes.forget();
    let on_player = {
        let app = app.clone();
        Closure::<dyn FnMut(web_sys::MessageEvent)>::new(move |e: web_sys::MessageEvent| {
            let Some(text) = e.data().as_string() else { return };
            let Ok(event) = serde_json::from_str::<PlayerEvent>(&text) else { return };
            let name = event.name.clone();
            app.borrow_mut().player_changed(event);
            // A friend's face is asked for once; until it has come, or if there is none, the marker is plain.
            let Some(name) = name else { return };
            if app.borrow().faces.contains_key(&name) {
                return;
            }
            let Ok(img) = HtmlImageElement::new() else { return };
            let a = app.clone();
            let loaded = Closure::<dyn FnMut()>::new(move || a.borrow_mut().dirty = true);
            img.set_onload(Some(loaded.as_ref().unchecked_ref()));
            loaded.forget();
            img.set_src(&format!("/api/face/{}.png", js_sys::encode_uri_component(&name)));
            app.borrow_mut().faces.insert(name, img);
        })
    };
    let _ = source.add_event_listener_with_callback("player", on_player.as_ref().unchecked_ref());
    on_player.forget();
    let on_waypoints = {
        let app = app.clone();
        Closure::<dyn FnMut(web_sys::MessageEvent)>::new(move |e: web_sys::MessageEvent| {
            let Some(text) = e.data().as_string() else { return };
            let Ok(list) = serde_json::from_str::<Vec<Waypoint>>(&text) else { return };
            let mut a = app.borrow_mut();
            // The open popup stays open if its waypoint is still there.
            let open = a.selected.and_then(|i| a.places.get(i)).filter(|p| p.kind == Kind::Waypoint).map(|p| p.id.clone());
            a.waypoints = list;
            a.refresh_places();
            if let Some(id) = open {
                let i = a.places.iter().position(|p| p.kind == Kind::Waypoint && p.id == id);
                a.select(i);
            }
        })
    };
    let _ = source.add_event_listener_with_callback("waypoints", on_waypoints.as_ref().unchecked_ref());
    on_waypoints.forget();
    // After a reconnect the server sends every marker again; one it doesn't send is gone.
    let on_open = {
        let app = app.clone();
        Closure::<dyn FnMut(web_sys::Event)>::new(move |_: web_sys::Event| {
            let mut a = app.borrow_mut();
            let t = now();
            for p in a.players.values_mut() {
                p.gone_at.get_or_insert(t);
            }
        })
    };
    let _ = source.add_event_listener_with_callback("open", on_open.as_ref().unchecked_ref());
    on_open.forget();
    // The page keeps the stream for as long as it's open.
    std::mem::forget(source);
}

// A region's biomes, given the URL folders they are in.
async fn fetch_region(key: &(String, i64, i64)) -> Option<Cells> {
    let name = js_sys::encode_uri_component(&format!("{},{}", key.1, key.2));
    let text = fetch_text(&format!("/biomes/{}/{}.json", key.0, name)).await?;
    Some(Cells::new(serde_json::from_str(&text).ok()?))
}

async fn fetch_all() -> (Vec<LayerJson>, Vec<BiomesJson>, ConfigJson) {
    let layers = fetch_text("/api/layers").await.and_then(|t| serde_json::from_str(&t).ok()).unwrap_or_default();
    let biomes = fetch_text("/api/biomes").await.and_then(|t| serde_json::from_str(&t).ok()).unwrap_or_default();
    let config = fetch_text("/api/config").await.and_then(|t| serde_json::from_str(&t).ok()).unwrap_or_default();
    (layers, biomes, config)
}
