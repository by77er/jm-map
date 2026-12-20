//! The jm-map viewer. JourneyMap's tiles, and the server's thumbnails of them, are drawn with
//! WebGL2. Pins, labels and the region and chunk grid go on a 2D canvas laid over it.
//!
//! Blocks map to the screen as  screen = (block - center) * scale + size / 2,  where `scale` is
//! device pixels per block. At each zoom the viewer picks the thumbnail level whose tiles are
//! closest to one texel a pixel, and while a tile loads it draws the part of a coarser tile that
//! covers the same ground.

use std::cell::RefCell;
use std::collections::{HashMap, HashSet};
use std::rc::Rc;

use serde::Deserialize;
use wasm_bindgen::prelude::*;
use wasm_bindgen::JsCast;
use wasm_bindgen_futures::JsFuture;
use web_sys::{
    AddEventListenerOptions, CanvasRenderingContext2d, HtmlCanvasElement, HtmlElement, HtmlImageElement,
    HtmlInputElement, HtmlOptionElement, HtmlSelectElement, KeyboardEvent, PointerEvent, Response,
    WebGl2RenderingContext as GL, WebGlProgram, WebGlTexture, WebGlUniformLocation, WheelEvent,
};

const TILE: f64 = 512.0;
const MAX_LEVEL: u32 = 6;
const MIN_SCALE: f64 = 1.0 / 128.0;
const MAX_SCALE: f64 = 32.0;
const MAX_TEXTURES: usize = 384;
const MAX_LOADING: usize = 12;
const FADE_MS: f64 = 300.0;

#[derive(Deserialize)]
struct LayerJson {
    path: Vec<String>,
    tiles: Vec<(i64, i64)>,
}

#[derive(Deserialize, Clone)]
struct Waypoint {
    world: String,
    name: String,
    x: i64,
    y: i64,
    z: i64,
    color: u32,
    dims: Vec<String>,
}

#[derive(Deserialize, Clone)]
struct Spot {
    shot: String,
    dim: String,
    biome: String,
    x: i64,
    y: i64,
    z: i64,
    notes: String,
}

#[derive(Clone, Copy, PartialEq)]
enum Dim {
    Overworld,
    Nether,
    End,
}

fn dimension_of(text: &str) -> Dim {
    let t = text.to_lowercase();
    if t.contains("nether") || t == "-1" {
        Dim::Nether
    } else if t.contains("end") || t == "1" {
        Dim::End
    } else {
        Dim::Overworld
    }
}

struct Layer {
    path: Vec<String>,
    label: String,
    world: String,
    dim: Dim,
    // levels[L] holds the tiles that exist at level L.
    levels: Vec<HashSet<(i64, i64)>>,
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
        let url_path = json
            .path
            .iter()
            .map(|p| String::from(js_sys::encode_uri_component(p)))
            .collect::<Vec<_>>()
            .join("/");
        let joined = json.path.join("/");
        Layer {
            label: json.path.join(" / "),
            world: json.path.iter().take(2).cloned().collect::<Vec<_>>().join("/"),
            dim: dimension_of(&joined),
            levels,
            url_path,
            path: json.path,
        }
    }

    fn url(&self, level: u32, x: i64, z: i64) -> String {
        let name = js_sys::encode_uri_component(&format!("{},{}", x, z));
        if level == 0 {
            format!("/tiles/{}/{}.png", self.url_path, name)
        } else {
            format!("/thumbs/{}/{}/{}.png", level, self.url_path, name)
        }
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

struct Marker {
    sx: f64,
    sy: f64,
    lines: Vec<String>,
}

struct App {
    canvas: HtmlCanvasElement,
    overlay: HtmlCanvasElement,
    ctx: CanvasRenderingContext2d,
    gl: GL,
    u_rect: WebGlUniformLocation,
    u_uv: WebGlUniformLocation,
    u_alpha: WebGlUniformLocation,
    layers: Vec<Layer>,
    waypoints: Vec<Waypoint>,
    spots: Vec<Spot>,
    current: usize,
    fading_from: Option<(usize, f64)>,
    cx: f64,
    cz: f64,
    scale: f64,
    textures: HashMap<Key, Tex>,
    frame: u64,
    dirty: bool,
    drag: Option<(f64, f64, f64)>,
    show_waypoints: bool,
    show_spots: bool,
    show_grid: bool,
    markers: Vec<Marker>,
    last_hash: String,
}

fn window() -> web_sys::Window {
    web_sys::window().expect("no window")
}

fn element<T: JsCast>(id: &str) -> T {
    window()
        .document()
        .and_then(|d| d.get_element_by_id(id))
        .unwrap_or_else(|| panic!("no #{}", id))
        .dyn_into::<T>()
        .unwrap_or_else(|_| panic!("#{} has the wrong type", id))
}

fn now() -> f64 {
    js_sys::Date::now()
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
        out vec4 color;
        void main() {
            vec4 c = texture(tile, t);
            color = vec4(c.rgb, c.a * alpha);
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

    // The level whose texels are closest to one device pixel.
    fn level(&self) -> u32 {
        let l = (1.0 / self.scale).log2().floor();
        if l < 0.0 { 0 } else { (l as u32).min(MAX_LEVEL) }
    }

    fn request(&mut self, me: &Rc<RefCell<App>>, key: Key) {
        let loading = self.textures.values().filter(|t| matches!(t.state, TexState::Loading)).count();
        if loading >= MAX_LOADING {
            return;
        }
        let (layer, level, x, z) = key;
        let url = self.layers[layer].url(level, x, z);
        self.textures.insert(key, Tex { state: TexState::Loading, used: self.frame });
        let image = match HtmlImageElement::new() {
            Ok(i) => i,
            Err(_) => return,
        };
        let on_load = {
            let app = me.clone();
            let image = image.clone();
            Closure::once_into_js(move || {
                let mut a = app.borrow_mut();
                let gl = a.gl.clone();
                let texture = match gl.create_texture() {
                    Some(t) => t,
                    None => return,
                };
                gl.bind_texture(GL::TEXTURE_2D, Some(&texture));
                if gl
                    .tex_image_2d_with_u32_and_u32_and_html_image_element(
                        GL::TEXTURE_2D, 0, GL::RGBA as i32, GL::RGBA, GL::UNSIGNED_BYTE, &image,
                    )
                    .is_err()
                {
                    let used = a.frame;
                    a.textures.insert(key, Tex { state: TexState::Missing, used });
                    return;
                }
                gl.generate_mipmap(GL::TEXTURE_2D);
                gl.tex_parameteri(GL::TEXTURE_2D, GL::TEXTURE_MIN_FILTER, GL::LINEAR_MIPMAP_LINEAR as i32);
                // Blocks stay square and sharp when zoomed in.
                gl.tex_parameteri(GL::TEXTURE_2D, GL::TEXTURE_MAG_FILTER, GL::NEAREST as i32);
                gl.tex_parameteri(GL::TEXTURE_2D, GL::TEXTURE_WRAP_S, GL::CLAMP_TO_EDGE as i32);
                gl.tex_parameteri(GL::TEXTURE_2D, GL::TEXTURE_WRAP_T, GL::CLAMP_TO_EDGE as i32);
                let used = a.frame;
                a.textures.insert(key, Tex { state: TexState::Ready(texture), used });
                a.dirty = true;
            })
        };
        let on_error = {
            let app = me.clone();
            Closure::once_into_js(move || {
                let mut a = app.borrow_mut();
                let used = a.frame;
                a.textures.insert(key, Tex { state: TexState::Missing, used });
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

    // Draws one layer, returning whether every visible tile was ready.
    fn draw_layer(&mut self, me: &Rc<RefCell<App>>, li: usize, alpha: f64) -> bool {
        let level = self.level();
        let span = TILE * (1u64 << level) as f64;
        let (w, h) = self.size();
        let (bx0, bz0) = self.to_block(0.0, 0.0);
        let (bx1, bz1) = self.to_block(w, h);
        let (tx0, tz0) = ((bx0 / span).floor() as i64, (bz0 / span).floor() as i64);
        let (tx1, tz1) = ((bx1 / span).floor() as i64, (bz1 / span).floor() as i64);
        let mut complete = true;
        let mut wanted: Vec<Key> = Vec::new();
        for tz in tz0..=tz1 {
            for tx in tx0..=tx1 {
                if !self.layers[li].levels[level as usize].contains(&(tx, tz)) {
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
                complete = false;
                // Stand in with the part of a coarser tile that covers this one.
                for up in 1..=3u32 {
                    let parent = level + up;
                    if parent > MAX_LEVEL {
                        break;
                    }
                    let n = 1i64 << up;
                    let (px, pz) = (tx.div_euclid(n), tz.div_euclid(n));
                    if let Some(Tex { state: TexState::Ready(tex), used }) = self.textures.get_mut(&(li, parent, px, pz)) {
                        *used = frame;
                        let tex = tex.clone();
                        let part = 1.0 / n as f32;
                        let (ox, oz) = (tx.rem_euclid(n) as f32 * part, tz.rem_euclid(n) as f32 * part);
                        self.quad(sx0, sy0, sx1, sy1, [ox, oz, ox + part, oz + part], &tex, alpha);
                        break;
                    }
                }
            }
        }
        // Load the tiles nearest the middle first.
        let (mx, mz) = (self.cx / span, self.cz / span);
        wanted.sort_by(|a, b| {
            let da = (a.2 as f64 + 0.5 - mx).powi(2) + (a.3 as f64 + 0.5 - mz).powi(2);
            let db = (b.2 as f64 + 0.5 - mx).powi(2) + (b.3 as f64 + 0.5 - mz).powi(2);
            da.partial_cmp(&db).unwrap_or(std::cmp::Ordering::Equal)
        });
        for key in wanted {
            self.request(me, key);
        }
        complete
    }

    fn draw_overlay(&mut self) {
        let (w, h) = self.size();
        let ctx = &self.ctx;
        ctx.clear_rect(0.0, 0.0, w, h);
        let dpr = window().device_pixel_ratio();

        if self.show_grid {
            let (bx0, bz0) = self.to_block(0.0, 0.0);
            let (bx1, bz1) = self.to_block(w, h);
            for (step, min_px, color) in [(16.0, 10.0, "rgba(255,255,255,0.10)"), (512.0, 40.0, "rgba(255,255,255,0.28)")] {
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
        }

        self.markers.clear();
        if self.layers.is_empty() {
            return;
        }
        let layer = &self.layers[self.current];
        let dim = layer.dim;
        let world = layer.world.clone();
        let labels = self.scale >= 1.0 / 8.0;
        ctx.set_font(&format!("{}px system-ui, sans-serif", (12.0 * dpr).round()));
        let r = 6.0 * dpr;

        if self.show_waypoints {
            for wp in self.waypoints.clone() {
                if wp.world != world {
                    continue;
                }
                let dims: Vec<Dim> = if wp.dims.is_empty() {
                    vec![Dim::Overworld]
                } else {
                    wp.dims.iter().map(|d| dimension_of(d)).collect()
                };
                if !dims.contains(&dim) {
                    continue;
                }
                let (sx, sy) = self.to_screen(wp.x as f64 + 0.5, wp.z as f64 + 0.5);
                if sx < -50.0 || sy < -50.0 || sx > w + 50.0 || sy > h + 50.0 {
                    continue;
                }
                ctx.begin_path();
                let _ = ctx.arc(sx, sy, r, 0.0, std::f64::consts::TAU);
                ctx.set_fill_style_str(&format!("#{:06x}", wp.color & 0xFFFFFF));
                ctx.fill();
                ctx.set_stroke_style_str("#000");
                ctx.set_line_width(2.0 * dpr);
                ctx.stroke();
                if labels {
                    label(ctx, &wp.name, sx + r + 3.0 * dpr, sy + 4.0 * dpr, dpr);
                }
                self.markers.push(Marker { sx, sy, lines: vec![wp.name.clone(), format!("{}, {}, {}", wp.x, wp.y, wp.z)] });
            }
        }
        if self.show_spots {
            for s in self.spots.clone() {
                if dimension_of(&s.dim) != dim {
                    continue;
                }
                let (sx, sy) = self.to_screen(s.x as f64 + 0.5, s.z as f64 + 0.5);
                if sx < -50.0 || sy < -50.0 || sx > w + 50.0 || sy > h + 50.0 {
                    continue;
                }
                ctx.begin_path();
                ctx.move_to(sx, sy - r);
                ctx.line_to(sx + r, sy);
                ctx.line_to(sx, sy + r);
                ctx.line_to(sx - r, sy);
                ctx.close_path();
                ctx.set_fill_style_str("#ffd54a");
                ctx.fill();
                ctx.set_stroke_style_str("#000");
                ctx.set_line_width(2.0 * dpr);
                ctx.stroke();
                let title = if s.notes.is_empty() { s.shot.clone() } else { s.notes.clone() };
                self.markers.push(Marker {
                    sx,
                    sy,
                    lines: vec![title, format!("{}, {}, {}", s.x, s.y, s.z), format!("{} · {}", s.biome, s.shot)],
                });
            }
        }
    }

    fn render(&mut self, me: &Rc<RefCell<App>>) {
        // Keep the canvases at the element's size in device pixels.
        let dpr = window().device_pixel_ratio();
        // Measure the container, not the canvas, so the canvas's own size can't feed back into it.
        let (pw, ph) = match self.canvas.parent_element() {
            Some(p) => (p.client_width(), p.client_height()),
            None => (self.canvas.client_width(), self.canvas.client_height()),
        };
        let cw = ((pw.max(1) as f64) * dpr).round().min(8192.0) as u32;
        let ch = ((ph.max(1) as f64) * dpr).round().min(8192.0) as u32;
        if cw != self.canvas.width() || ch != self.canvas.height() {
            self.canvas.set_width(cw);
            self.canvas.set_height(ch);
            self.overlay.set_width(cw);
            self.overlay.set_height(ch);
            self.dirty = true;
        }
        let fading = match self.fading_from {
            Some((_, start)) => now() - start < FADE_MS,
            None => false,
        };
        if !self.dirty && !fading {
            return;
        }
        self.dirty = false;
        self.frame += 1;
        let gl = self.gl.clone();
        gl.viewport(0, 0, cw as i32, ch as i32);
        gl.clear_color(0.04, 0.04, 0.05, 1.0);
        gl.clear(GL::COLOR_BUFFER_BIT);
        if !self.layers.is_empty() {
            let mut complete = true;
            match self.fading_from {
                Some((from, start)) if fading => {
                    let t = ((now() - start) / FADE_MS).clamp(0.0, 1.0);
                    complete &= self.draw_layer(me, from, 1.0);
                    complete &= self.draw_layer(me, self.current, t);
                }
                _ => {
                    self.fading_from = None;
                    complete &= self.draw_layer(me, self.current, 1.0);
                }
            }
            if !complete {
                // Draw again once tiles arrive; their loads set `dirty`.
            }
        }
        self.draw_overlay();
        self.evict();
        self.save_hash();
    }

    fn save_hash(&mut self) {
        let hash = format!("#{:.0},{:.0},{:.2},{}", self.cx, self.cz, self.scale.log2(), self.current);
        if hash != self.last_hash {
            let _ = window().history().and_then(|h| h.replace_state_with_url(&JsValue::NULL, "", Some(&hash)));
            self.last_hash = hash;
        }
    }

    fn click(&self, sx: f64, sy: f64) {
        let info: HtmlElement = element("info");
        let dpr = window().device_pixel_ratio();
        let reach = 10.0 * dpr;
        let mut best: Option<(&Marker, f64)> = None;
        for m in self.markers.iter() {
            let d = ((m.sx - sx).powi(2) + (m.sy - sy).powi(2)).sqrt();
            if d <= reach && best.map(|(_, bd)| d < bd).unwrap_or(true) {
                best = Some((m, d));
            }
        }
        match best {
            Some((m, _)) => {
                info.set_inner_text("");
                let document = window().document().unwrap();
                for (i, line) in m.lines.iter().enumerate() {
                    if let Ok(e) = document.create_element(if i == 0 { "strong" } else { "div" }) {
                        e.set_text_content(Some(line));
                        let _ = info.append_child(&e);
                    }
                }
                let _ = info.style().set_property("left", &format!("{}px", m.sx / dpr + 12.0));
                let _ = info.style().set_property("top", &format!("{}px", m.sy / dpr + 12.0));
                info.set_hidden(false);
            }
            None => info.set_hidden(true),
        }
    }
}

fn label(ctx: &CanvasRenderingContext2d, text: &str, x: f64, y: f64, dpr: f64) {
    ctx.set_line_width(3.0 * dpr);
    ctx.set_stroke_style_str("rgba(0,0,0,0.85)");
    let _ = ctx.stroke_text(text, x, y);
    ctx.set_fill_style_str("#fff");
    let _ = ctx.fill_text(text, x, y);
}

fn listen<E: wasm_bindgen::convert::FromWasmAbi + 'static>(target: &web_sys::EventTarget, kind: &str, passive: bool, f: impl FnMut(E) + 'static) {
    let closure = Closure::<dyn FnMut(E)>::new(f);
    let options = AddEventListenerOptions::new();
    options.set_passive(passive);
    let _ = target.add_event_listener_with_callback_and_add_event_listener_options(kind, closure.as_ref().unchecked_ref(), &options);
    closure.forget();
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
    gl.blend_func(GL::SRC_ALPHA, GL::ONE_MINUS_SRC_ALPHA);
    gl.uniform1i(gl.get_uniform_location(&prog, "tile").as_ref(), 0);

    let (layers, waypoints, spots) = futures_join().await;
    let mut layers: Vec<Layer> = layers.into_iter().map(Layer::new).collect();
    layers.sort_by(|a, b| a.label.cmp(&b.label));

    // Restore the view from the address, as #x,z,log2(scale),layer.
    let hash = window().location().hash().unwrap_or_default();
    let parts: Vec<f64> = hash.trim_start_matches('#').split(',').filter_map(|p| p.parse().ok()).collect();
    let preferred = layers
        .iter()
        .position(|l| {
            let p = l.path.join("/").to_lowercase();
            p.contains("overworld") && p.ends_with("day")
        })
        .unwrap_or(0);
    let current = match parts.get(3) {
        Some(&i) if (i as usize) < layers.len() => i as usize,
        _ => preferred,
    };
    let (mut cx, mut cz, mut scale) = (0.0, 0.0, 0.25);
    if parts.len() >= 3 {
        cx = parts[0];
        cz = parts[1];
        scale = 2f64.powf(parts[2]).clamp(MIN_SCALE, MAX_SCALE);
    } else if let Some(layer) = layers.get(current) {
        let n = layer.levels[0].len().max(1) as f64;
        cx = layer.levels[0].iter().map(|t| (t.0 as f64 + 0.5) * TILE).sum::<f64>() / n;
        cz = layer.levels[0].iter().map(|t| (t.1 as f64 + 0.5) * TILE).sum::<f64>() / n;
    }

    let select: HtmlSelectElement = element("layer");
    for (i, layer) in layers.iter().enumerate() {
        let option = HtmlOptionElement::new_with_text_and_value(
            &format!("{} ({})", layer.label, layer.levels[0].len()),
            &i.to_string(),
        )?;
        select.add_with_html_option_element(&option)?;
    }
    select.set_value(&current.to_string());
    let empty: HtmlElement = element("empty");
    empty.set_hidden(!layers.is_empty());

    let app = Rc::new(RefCell::new(App {
        canvas: canvas.clone(),
        overlay,
        ctx,
        gl: gl.clone(),
        u_rect: gl.get_uniform_location(&prog, "rect").ok_or("no rect")?,
        u_uv: gl.get_uniform_location(&prog, "uv").ok_or("no uv")?,
        u_alpha: gl.get_uniform_location(&prog, "alpha").ok_or("no alpha")?,
        layers,
        waypoints,
        spots,
        current,
        fading_from: None,
        cx,
        cz,
        scale,
        textures: HashMap::new(),
        frame: 0,
        dirty: true,
        drag: None,
        show_waypoints: true,
        show_spots: true,
        show_grid: true,
        markers: Vec::new(),
        last_hash: String::new(),
    }));

    let target: &web_sys::EventTarget = canvas.as_ref();
    {
        let app = app.clone();
        listen(target, "wheel", false, move |e: WheelEvent| {
            e.prevent_default();
            let dpr = window().device_pixel_ratio();
            let delta = match e.delta_mode() {
                1 => e.delta_y() * 16.0,
                2 => e.delta_y() * 400.0,
                _ => e.delta_y(),
            };
            app.borrow_mut().zoom_at(e.offset_x() as f64 * dpr, e.offset_y() as f64 * dpr, (-delta * 0.0015).exp());
            let info: HtmlElement = element("info");
            info.set_hidden(true);
        });
    }
    {
        let app = app.clone();
        let canvas = canvas.clone();
        listen(target, "pointerdown", true, move |e: PointerEvent| {
            let _ = canvas.set_pointer_capture(e.pointer_id());
            let dpr = window().device_pixel_ratio();
            app.borrow_mut().drag = Some((e.offset_x() as f64 * dpr, e.offset_y() as f64 * dpr, 0.0));
        });
    }
    {
        let app = app.clone();
        listen(target, "pointermove", true, move |e: PointerEvent| {
            let dpr = window().device_pixel_ratio();
            let (sx, sy) = (e.offset_x() as f64 * dpr, e.offset_y() as f64 * dpr);
            let mut a = app.borrow_mut();
            if let Some((px, py, moved)) = a.drag {
                let scale = a.scale;
                a.cx -= (sx - px) / scale;
                a.cz -= (sy - py) / scale;
                let moved = moved + (sx - px).abs() + (sy - py).abs();
                a.drag = Some((sx, sy, moved));
                a.dirty = true;
                if moved >= 6.0 * dpr {
                    // A popup would no longer point at its pin.
                    let info: HtmlElement = element("info");
                    info.set_hidden(true);
                }
            }
            let (bx, bz) = a.to_block(sx, sy);
            let cursor: HtmlElement = element("cursor");
            cursor.set_inner_text(&format!("X {}  Z {}", bx.floor(), bz.floor()));
        });
    }
    {
        let app = app.clone();
        listen(target, "pointerup", true, move |e: PointerEvent| {
            let dpr = window().device_pixel_ratio();
            let mut a = app.borrow_mut();
            if let Some((_, _, moved)) = a.drag.take() {
                if moved < 6.0 * dpr {
                    a.click(e.offset_x() as f64 * dpr, e.offset_y() as f64 * dpr);
                }
            }
        });
    }
    {
        let app = app.clone();
        listen(target, "dblclick", true, move |e: web_sys::MouseEvent| {
            let dpr = window().device_pixel_ratio();
            app.borrow_mut().zoom_at(e.offset_x() as f64 * dpr, e.offset_y() as f64 * dpr, 2.0);
        });
    }
    {
        let app = app.clone();
        let doc: web_sys::EventTarget = window().document().unwrap().into();
        listen(&doc, "keydown", true, move |e: KeyboardEvent| {
            let mut a = app.borrow_mut();
            let (w, h) = a.size();
            match e.key().as_str() {
                "+" | "=" => a.zoom_at(w / 2.0, h / 2.0, 1.5),
                "-" | "_" => a.zoom_at(w / 2.0, h / 2.0, 1.0 / 1.5),
                _ => {}
            }
        });
    }
    {
        let app = app.clone();
        let s = select.clone();
        let target: &web_sys::EventTarget = select.as_ref();
        listen(target, "change", true, move |_: web_sys::Event| {
            let mut a = app.borrow_mut();
            if let Ok(i) = s.value().parse::<usize>() {
                if i < a.layers.len() && i != a.current {
                    a.fading_from = Some((a.current, now()));
                    a.current = i;
                    a.dirty = true;
                }
            }
        });
    }
    for (id, which) in [("show-waypoints", 0), ("show-shots", 1), ("show-grid", 2)] {
        let app = app.clone();
        let input: HtmlInputElement = element(id);
        let i2 = input.clone();
        let target: &web_sys::EventTarget = input.as_ref();
        listen(target, "change", true, move |_: web_sys::Event| {
            let mut a = app.borrow_mut();
            let on = i2.checked();
            match which {
                0 => a.show_waypoints = on,
                1 => a.show_spots = on,
                _ => a.show_grid = on,
            }
            a.dirty = true;
        });
    }

    start_loop(app);
    Ok(())
}

async fn futures_join() -> (Vec<LayerJson>, Vec<Waypoint>, Vec<Spot>) {
    let layers = fetch_text("/api/layers").await.and_then(|t| serde_json::from_str(&t).ok()).unwrap_or_default();
    let waypoints = fetch_text("/api/waypoints").await.and_then(|t| serde_json::from_str(&t).ok()).unwrap_or_default();
    let spots = fetch_text("/api/coords").await.and_then(|t| serde_json::from_str(&t).ok()).unwrap_or_default();
    (layers, waypoints, spots)
}
