// The History panel and its timeline: where a player who shares their location went.
//
// The server keeps a file a day (UTC) for each player (src/history.rt), and says when they were
// online over all their days (periods.json). The timeline under the map is drawn from those periods:
// zoomed out, a bar a day as tall as that day's play; nearer, each login as a bar, with the time
// offline between squeezed to a small labelled gap; nearer still, the hours and the events. Two
// handles choose a stretch of it, across as many logins as you like, and a playhead moves freely in
// it. The map draws the path of that stretch (the Rust viewer, from what this leaves on the
// overlay), and the panel lists its stops and trips. New lines come live, as the server records
// them, through the viewer's stream of events, so the timeline grows as the player plays.
const overlay = document.getElementById("overlay");
const playerPick = document.getElementById("history-player");
const list = document.getElementById("history-list");
const note = document.getElementById("history-note");
const mine = document.getElementById("history-mine");
const count = document.getElementById("history-count");
const strip = document.getElementById("timeline");
const canvas = document.getElementById("tl-canvas");
const who = document.getElementById("tl-who");
const rangeText = document.getElementById("tl-range");
const liveChip = document.getElementById("tl-live");

const MIN = 60 * 1000;
const HOUR = 60 * MIN;
const DAY = 24 * HOUR;
// Places further apart than this, with no break between, are of different logins (as the server
// has it, src/history.rt GAP).
const GAP = 2 * MIN;
// Offline for less than this is "dropped out", within one sitting.
const DROP = 5 * MIN;
// A stay: places all within NEAR blocks of where it began, for at least STAY.
const NEAR = 32;
const STAY = 3 * MIN;
// A waypoint this near names a place.
const NAMED = 64;
// The timeline: a day's width below which it is one bar, and the gap that stands for days without play.
const DETAIL = 140;
const SKIP = 34;
const SNAP = 6;
const DIMS = { overworld: "Overworld", the_nether: "Nether", the_end: "End" };
const ENTERED = { overworld: "Back in the Overworld", the_nether: "Entered the Nether", the_end: "Entered the End" };
const BEFORE = { overworld: "going back to the Overworld", the_nether: "entering the Nether", the_end: "entering the End" };

let players = [];
let name = "";
// When the player was online: [{a, b, open}], oldest first; open while it may still grow.
let periods = [];
// The lines of each day (UTC) that has been read: day → rows, in order.
const days = new Map();
const asked = new Set();
// The chosen stretch, the playhead, and whether they follow the player as they play.
let range = null; // {a, b}
let head = null;
let pinned = false;
let following = false;
let waypoints = [];

// The timeline's view: how wide a day is, and how far along it is scrolled, in CSS pixels.
let dayWidth = 400;
let scroll = 0;

const el = (tag, cls, text) => {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text != null) e.textContent = text;
  return e;
};
const clock = (t) => new Date(t).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
const hourLabel = (t) => new Date(t).toLocaleTimeString([], new Date(t).getMinutes() ? { hour: "numeric", minute: "2-digit" } : { hour: "numeric" });
function span(ms) {
  if (ms < MIN) return "under a minute";
  const m = Math.round(ms / MIN);
  if (m < 60) return `${m} min`;
  const h = Math.floor(m / 60);
  if (h < 48) return m % 60 ? `${h} h ${m % 60} min` : `${h} h`;
  const d = Math.floor(h / 24);
  return h % 24 ? `${d} d ${h % 24} h` : `${d} d`;
}
const short = (ms) => (ms < HOUR ? `${Math.max(1, Math.round(ms / MIN))} min` : ms < 2 * DAY ? `${Math.round(ms / HOUR)} h` : `${Math.round(ms / DAY)} d`);
const midnight = (t) => {
  const d = new Date(t);
  return new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
};
const nextMidnight = (m) => {
  const d = new Date(m);
  return new Date(d.getFullYear(), d.getMonth(), d.getDate() + 1).getTime();
};
function dayName(t) {
  const m = midnight(t);
  const today = midnight(Date.now());
  if (m === today) return "Today";
  if (nextMidnight(m) === today) return "Yesterday";
  return new Date(t).toLocaleDateString([], { weekday: "short", day: "numeric", month: "short" });
}
const utcDay = (t) => new Date(t).toISOString().slice(0, 10);
const dimName = (d) => DIMS[d] || d;

// ---- Reading the lines --------------------------------------------------------------------------

function parse(line) {
  const r = line.trim().split(" ");
  if (r[0] === "P" && r.length === 6) {
    const p = { k: "P", t: Number(r[1]), dim: r[2], x: Number(r[3]), y: Number(r[4]), z: Number(r[5]) };
    return [p.t, p.x, p.y, p.z].every(Number.isFinite) ? p : null;
  }
  if (r[0] === "B" && r.length === 3 && Number.isFinite(Number(r[1]))) return { k: "B", t: Number(r[1]), why: r[2] };
  return null;
}

// Every row read so far, in time order.
function allRows() {
  return [...days.keys()].sort().flatMap((d) => days.get(d));
}

// The rows of a stretch as pieces of path, the breaks between them, and what happened.
function model(a, b) {
  const rows = allRows();
  const out = { a, b, pieces: [], breaks: [] };
  let piece = null;
  let last = null;
  let pending = null;
  for (const r of rows) {
    if (r.k === "B") {
      if (last && !pending) pending = { t: r.t, why: r.why, from: last };
      piece = null;
      continue;
    }
    if (last && !pending && (r.t - last.t > GAP || r.dim !== last.dim)) pending = { t: last.t, why: r.dim !== last.dim ? "dimension" : "offline", from: last };
    if (pending) {
      if (pending.t <= b && r.t >= a) out.breaks.push({ ...pending, to: r });
      pending = null;
      piece = null;
    }
    last = r;
    if (r.t < a || r.t > b) continue;
    if (!piece) {
      piece = { dim: r.dim, pts: [] };
      out.pieces.push(piece);
    }
    piece.pts.push(r);
  }
  if (pending && pending.t >= a && pending.t <= b) out.breaks.push({ ...pending, to: null });
  return out;
}

// Where the player was at a time: between two places of a piece, in proportion; in a break, where
// the piece before it ended.
function placeAt(pieces, t) {
  let before = null;
  for (const piece of pieces) {
    const pts = piece.pts;
    if (!pts.length || pts[0].t > t) continue;
    before = pts[pts.length - 1];
    if (pts[pts.length - 1].t < t) continue;
    for (let i = 0; i + 1 < pts.length; i++) {
      const p = pts[i], q = pts[i + 1];
      if (p.t <= t && t <= q.t) {
        const u = q.t > p.t ? (t - p.t) / (q.t - p.t) : 0;
        return { dim: p.dim, x: p.x + (q.x - p.x) * u, z: p.z + (q.z - p.z) * u };
      }
    }
    return pts[pts.length - 1];
  }
  return before;
}

function placeName(p) {
  let best = null;
  for (const w of waypoints) {
    if (w.dimension !== `minecraft:${p.dim}`) continue;
    const d = Math.hypot(w.x - p.x, w.z - p.z);
    if (d <= NAMED && (!best || d < best.d)) best = { d, name: w.name };
  }
  return best ? `Near ${best.name}` : `${Math.round(p.x)}, ${Math.round(p.z)}`;
}

// ---- Loading ------------------------------------------------------------------------------------

async function loadDay(day) {
  if (asked.has(day)) return;
  asked.add(day);
  const r = await fetch(`/api/history/${encodeURIComponent(name)}/${day}.txt`, { cache: "no-store" }).catch(() => null);
  const text = r && r.ok ? await r.text() : "";
  const rows = text.split("\n").map(parse).filter(Boolean);
  // Lines that came live meanwhile and are newer than the file stay.
  const live = (days.get(day) || []).filter((x) => !rows.length || x.t > rows[rows.length - 1].t);
  days.set(day, rows.concat(live));
}

// Reads the days that a stretch needs, then shows it.
async function need(a, b) {
  const wanted = [];
  for (let t = Date.parse(utcDay(a)); t <= b; t += DAY) wanted.push(utcDay(t));
  const missing = wanted.filter((d) => !asked.has(d));
  if (missing.length) {
    await Promise.all(missing.map(loadDay));
    render();
  }
}

function joinPeriods(raw) {
  const out = [];
  for (const [a, b] of raw.sort((x, y) => x[0] - y[0])) {
    const last = out[out.length - 1];
    if (last && a - last.b <= GAP) last.b = Math.max(last.b, b);
    else out.push({ a, b, open: false });
  }
  return out;
}

const latest = () => (periods.length ? periods[periods.length - 1] : null);
// Online now: the last login has a place from the last minute, and no offline break after it.
const online = () => {
  const p = latest();
  return !!p && p.open && Date.now() - p.b < 75 * 1000;
};

// The stretch shown first: the latest login, or the last few hours of play if it was short.
function defaultRange() {
  const p = latest();
  if (!p) return null;
  let a = p.a;
  let play = p.b - p.a;
  for (let i = periods.length - 2; i >= 0 && play < 2 * HOUR && periods.length - i <= 6; i--) {
    if (p.b - periods[i].a > 2 * DAY) break;
    a = periods[i].a;
    play += periods[i].b - periods[i].a;
  }
  return { a, b: p.b };
}

async function choose(player) {
  name = player;
  periods = [];
  days.clear();
  asked.clear();
  range = null;
  head = null;
  mine.hidden = !(name && signedInAs(name));
  if (!name) {
    strip.hidden = true;
    document.body.classList.remove("timeline");
    note.hidden = false;
    list.replaceChildren();
    show();
    return;
  }
  const r = await fetch(`/api/history/${encodeURIComponent(name)}/periods.json`, { cache: "no-store" }).catch(() => null);
  const json = r && r.ok ? await r.json().catch(() => ({})) : {};
  if (name !== player) return;
  periods = joinPeriods(json.periods || []);
  const last = latest();
  if (last) last.open = true;
  strip.hidden = false;
  document.body.classList.add("timeline");
  who.textContent = name;
  note.hidden = periods.length > 0;
  range = defaultRange();
  pinned = online();
  following = true;
  head = range ? range.b : null;
  fitView();
  render();
  if (range) {
    await need(range.a, range.b);
    const p = placeAt(model(range.a, range.b).pieces, head);
    if (p) goto(p);
  }
}

// ---- What the map draws ---------------------------------------------------------------------------

function show(m) {
  const track = { pieces: [], marks: [], at: null };
  if (m && range) {
    const age = (t) => 0.35 + 0.65 * (range.b > range.a ? (t - range.a) / (range.b - range.a) : 1);
    // Long pieces are cut in eight by age, so that older parts are fainter.
    const step = Math.max((range.b - range.a) / 8, MIN);
    for (const piece of m.pieces) {
      if (piece.dim === "the_end") continue;
      let part = [];
      let bucket = null;
      for (const p of piece.pts) {
        const k = Math.floor((p.t - range.a) / step);
        if (bucket !== null && k !== bucket && part.length) {
          track.pieces.push({ dim: `minecraft:${piece.dim}`, a: age(part[0][0]), pts: part.concat([[p.t, p.x, p.z]]) });
          part = [];
        }
        bucket = k;
        part.push([p.t, p.x, p.z]);
      }
      if (part.length) track.pieces.push({ dim: `minecraft:${piece.dim}`, a: age(part[0][0]), pts: part });
    }
    for (const br of m.breaks) {
      const from = br.from;
      if (br.why === "dimension" && br.to) {
        if (br.to.dim === "the_end") {
          // The End isn't drawn: one badge where they went in, saying for how long.
          const back = m.breaks.find((x) => x.why === "dimension" && x.from.dim === "the_end" && x.t >= br.t);
          const stay = (back ? back.t : (head ?? br.to.t)) - br.to.t;
          track.marks.push({ kind: "end", dim: `minecraft:${from.dim}`, x: from.x, z: from.z, t: br.t, before: BEFORE.the_end, label: `in the End, ${span(stay)}` });
          continue;
        }
        if (from.dim === "the_end") continue;
        track.marks.push({ kind: "dimension", dim: `minecraft:${from.dim}`, x: from.x, z: from.z, t: br.t, before: BEFORE[br.to.dim] || "a portal" });
        track.marks.push({ kind: "dimension", dim: `minecraft:${br.to.dim}`, x: br.to.x, z: br.to.z });
      } else if (br.why === "teleport") {
        track.marks.push({ kind: "teleport", dim: `minecraft:${from.dim}`, x: from.x, z: from.z, t: br.t, before: "teleporting" });
        if (br.to) track.marks.push({ kind: "teleport", dim: `minecraft:${br.to.dim}`, x: br.to.x, z: br.to.z });
      } else if (br.why === "died") {
        track.marks.push({ kind: "died", dim: `minecraft:${from.dim}`, x: from.x, z: from.z, t: br.t, before: "dying" });
      } else if (br.why === "offline") {
        track.marks.push({ kind: "offline", dim: `minecraft:${from.dim}`, x: from.x, z: from.z, t: br.t, before: "leaving" });
      }
    }
    const at = head != null ? placeAt(m.pieces, head) : null;
    if (at) track.at = { dim: `minecraft:${at.dim}`, x: at.x, z: at.z };
  }
  overlay.dataset.track = JSON.stringify(track);
  overlay.dataset.trackAt = head == null ? "" : String(head);
  overlay.dispatchEvent(new Event("track"));
}

function goto(p) {
  overlay.dataset.goto = `minecraft:${p.dim},${Math.round(p.x)},${Math.round(p.z)}`;
  overlay.dispatchEvent(new Event("goto"));
}

// ---- Stops and trips ------------------------------------------------------------------------------

// What happened in the stretch, in order: stays, travel between them, deaths, portals, teleports,
// and leaving and joining. Each with the span it covers.
function entries(m) {
  const out = [];
  const breakAt = new Map(m.breaks.map((b) => [b.from, b]));
  let travel = null;
  const endTravel = () => {
    if (travel && travel.b - travel.a >= MIN) {
      const via = travel.dims.has("the_nether") && travel.dims.size > 1 ? " \u00b7 through the Nether" : travel.dims.has("the_nether") ? " \u00b7 in the Nether" : "";
      out.push({ icon: "\u2192", text: `Travelled \u00b7 ${span(travel.b - travel.a)} \u00b7 ${distance(travel.dist)}`, sub: `${clock(travel.a)}\u2013${clock(travel.b)}${via}`, a: travel.a, b: travel.b, at: travel.end });
    }
    travel = null;
  };
  const move = (p, q) => {
    if (!travel) travel = { a: p.t, b: p.t, dist: 0, dims: new Set(), end: p };
    travel.b = q.t;
    travel.end = q;
    travel.dims.add(q.dim);
    travel.dist += Math.hypot(q.x - p.x, q.z - p.z) * (q.dim === "the_nether" ? 8 : 1);
  };
  // A break from before the stretch into it, such as a portal.
  for (const br of m.breaks) {
    if (br.from.t < m.a) out.push(...breakEntries(br).filter((x) => x.a >= m.a || x.b >= m.a));
  }
  out.push(...comings(m));
  for (const piece of m.pieces) {
    const pts = piece.pts;
    let i = 0;
    while (i < pts.length) {
      let j = i;
      while (j + 1 < pts.length && Math.hypot(pts[j + 1].x - pts[i].x, pts[j + 1].z - pts[i].z) <= NEAR) j++;
      if (pts[j].t - pts[i].t >= STAY) {
        endTravel();
        const run = pts.slice(i, j + 1);
        const mid = { dim: piece.dim, x: run.reduce((s, p) => s + p.x, 0) / run.length, z: run.reduce((s, p) => s + p.z, 0) / run.length };
        out.push({ icon: "\u25cf", text: `${placeName(mid)} \u00b7 ${span(pts[j].t - pts[i].t)}`, sub: `${clock(pts[i].t)}\u2013${clock(pts[j].t)}${piece.dim !== "overworld" ? " \u00b7 " + dimName(piece.dim) : ""}`, a: pts[i].t, b: pts[j].t, at: mid });
        if (j + 1 < pts.length) move(pts[j], pts[j + 1]);
        i = j + 1;
      } else {
        if (i + 1 < pts.length) move(pts[i], pts[i + 1]);
        i++;
      }
    }
    const br = breakAt.get(pts[pts.length - 1]);
    if (br && br.why !== "dimension") endTravel();
    if (br) out.push(...breakEntries(br));
  }
  endTravel();
  return out.sort((x, y) => x.a - y.a);
}

function breakEntries(br) {
  const from = br.from;
  const to = br.to;
  if (br.why === "died") return [{ icon: "\ud83d\udc80", text: `Died \u00b7 ${placeName(from)}`, sub: `${clock(br.t)}${from.dim !== "overworld" ? " \u00b7 " + dimName(from.dim) : ""}`, a: br.t, b: br.t, at: from }];
  if (br.why === "teleport") return [{ icon: "\ud83c\udf00", text: `Teleported${to ? " to " + placeName(to) : ""}`, sub: clock(to ? to.t : br.t), a: br.t, b: to ? to.t : br.t, at: to || from }];
  if (br.why === "dimension" && to) return [{ icon: "\ud83d\udfe3", text: ENTERED[to.dim] || `Entered ${to.dim}`, sub: `${clock(to.t)} \u00b7 ${placeName(to)}`, a: br.t, b: to.t, at: to.dim === "the_end" ? from : to }];
  return [];
}

// Leaving and joining, from when the player was online, so that they show even where the day
// before the stretch hasn't been read.
function comings(m) {
  const out = [];
  const inside = (t) => t >= m.a && t <= m.b;
  const where = (t) => {
    const p = placeAt(m.pieces, t);
    return p ? { at: p, sub: placeName(p) } : {};
  };
  for (let i = 0; i < periods.length; i++) {
    const p = periods[i];
    const q = periods[i - 1];
    const gap = q ? p.a - q.b : Infinity;
    if (q && gap < DROP) {
      if (p.a >= m.a && q.b <= m.b) out.push({ icon: "\ud83d\udd0c", text: `Dropped out for ${span(gap)}`, ...where(q.b), sub: clock(q.b), a: q.b, b: p.a });
    } else {
      if (q && inside(q.b)) out.push({ icon: "\ud83d\udd0c", text: `Left ${clock(q.b)}`, ...where(q.b), a: q.b, b: q.b });
      if (inside(p.a)) out.push({ icon: "\u25b6", text: q ? `Joined ${clock(p.a)} \u00b7 ${short(gap)} later` : `Joined ${clock(p.a)}`, ...where(p.a), a: p.a, b: p.a });
    }
  }
  const last = latest();
  if (last && !online() && inside(last.b)) out.push({ icon: "\ud83d\udd0c", text: `Left ${clock(last.b)}`, ...where(last.b), a: last.b, b: last.b });
  return out;
}

function distance(blocks) {
  return blocks >= 1000 ? `${(blocks / 1000).toFixed(1)} km` : `${Math.round(blocks)} m`;
}

let shownEntries = [];
function listEntries(m) {
  const items = entries(m);
  shownEntries = items;
  list.replaceChildren();
  let lastDay = null;
  for (const item of items) {
    const d = midnight(item.a);
    if (d !== lastDay) {
      list.append(el("li", "history-day", dayName(item.a)));
      lastDay = d;
    }
    const button = el("button", "place");
    button.type = "button";
    button.append(el("span", "place-icon", item.icon));
    const words = el("span", "place-text");
    words.append(el("span", "place-name", item.text));
    if (item.sub) words.append(el("span", "place-xyz", item.sub));
    button.append(words);
    let pressed = 0;
    button.addEventListener("pointerdown", () => (pressed = Date.now()));
    button.addEventListener("click", (e) => pick(item, e.shiftKey || Date.now() - pressed > 500));
    item.button = button;
    const li = el("li");
    li.append(button);
    list.append(li);
  }
  if (!items.length) list.append(el("li", "place-empty", range ? "Nothing in this stretch yet" : "No history yet"));
  markEntries();
}

function markEntries() {
  for (const item of shownEntries) {
    if (!item.button) continue;
    item.button.classList.toggle("at", head != null && item.a <= head && head <= Math.max(item.b, item.a + 1000));
  }
}

// An entry tapped: its span becomes the stretch (or, with shift or a long press, the stretch grows
// to take it in), and the map goes there.
function pick(item, extend) {
  const a = item.a, b = Math.max(item.b, item.a + 1000);
  range = extend && range ? { a: Math.min(range.a, a), b: Math.max(range.b, b) } : { a: item.a === item.b ? Math.max(item.a - 5 * MIN, firstTime()) : a, b: item.a === item.b ? Math.min(item.b + 5 * MIN, lastTime()) : b };
  head = item.a;
  pinned = false;
  following = false;
  bringIntoView(range.a, range.b);
  render();
  if (item.at) goto(item.at);
}

// ---- The timeline -----------------------------------------------------------------------------------

const firstTime = () => (periods.length ? periods[0].a : Date.now());
const lastTime = () => (periods.length ? periods[periods.length - 1].b : Date.now());

// The days with play in the viewer's time, each with its pieces of logins: [{m, parts:[{a,b}], play}].
let dayList = [];
function makeDays() {
  const byDay = new Map();
  for (const p of periods) {
    let a = p.a;
    while (a <= p.b) {
      const m = midnight(a);
      const end = Math.min(p.b, nextMidnight(m) - 1);
      if (!byDay.has(m)) byDay.set(m, { m, parts: [], play: 0 });
      const d = byDay.get(m);
      d.parts.push({ a, b: end });
      d.play += end - a;
      a = nextMidnight(m);
    }
  }
  dayList = [...byDay.values()].sort((x, y) => x.m - y.m);
}

// Where each day starts on the strip, before scrolling; days without play between are one SKIP.
let layout = [];
function makeLayout() {
  layout = [];
  let x = 0;
  let prev = null;
  for (const d of dayList) {
    if (prev !== null && nextMidnight(prev) !== d.m) {
      const missed = Math.round((d.m - nextMidnight(prev)) / DAY);
      layout.push({ gap: true, x, w: SKIP, text: missed === 1 ? "1 day" : `${missed} days` });
      x += SKIP;
    }
    const inner = innerLayout(d, dayWidth);
    layout.push({ day: d, x, w: dayWidth, parts: inner });
    x += dayWidth + 2;
    prev = d.m;
  }
  return x;
}

// Within a wide day, each login gets room in proportion to how long it lasted, with a small gap
// for the time offline between; a narrow day is one bar.
function innerLayout(d, w) {
  if (w < DETAIL) return null;
  const n = d.parts.length;
  const g = w >= 500 ? 26 : 8;
  const room = w - (n - 1) * g;
  const total = d.parts.reduce((s, p) => s + Math.max(p.b - p.a, 1000), 0);
  if (room < n * 3) return null;
  let x = 0;
  return d.parts.map((p, i) => {
    const pw = Math.max(3, (room * Math.max(p.b - p.a, 1000)) / total);
    const out = { a: p.a, b: p.b, x, w: pw, gapAfter: i + 1 < n ? d.parts[i + 1].a - p.b : 0 };
    x += pw + g;
    return out;
  });
}

function itemOfTime(t) {
  const m = midnight(t);
  let found = null;
  for (const it of layout) {
    if (!it.day) continue;
    if (it.day.m === m) return it;
    if (it.day.m < m) found = it;
  }
  return found;
}

// A time's place on the strip, in CSS pixels from its left edge.
function timeToX(t) {
  const it = itemOfTime(t);
  if (!it) return -scroll;
  if (it.day.m !== midnight(t)) return it.x + it.w - scroll;
  if (!it.parts) return it.x + (it.w * (t - it.day.m)) / DAY - scroll;
  let x = it.x;
  for (let i = 0; i < it.parts.length; i++) {
    const p = it.parts[i];
    if (t < p.a) return it.x + p.x - scroll;
    if (t <= p.b) return it.x + p.x + (p.b > p.a ? (p.w * (t - p.a)) / (p.b - p.a) : 0) - scroll;
    x = it.x + p.x + p.w;
  }
  return x - scroll;
}

// The time at a place on the strip: in a gap, the nearer edge of a login.
function xToTime(sx) {
  const x = sx + scroll;
  let best = null;
  for (const it of layout) {
    if (!it.day) continue;
    if (x >= it.x && x <= it.x + it.w) {
      if (!it.parts) {
        const t = it.day.m + ((x - it.x) / it.w) * DAY;
        return clampToPlay(t);
      }
      let near = null;
      for (const p of it.parts) {
        const px = it.x + p.x;
        if (x >= px && x <= px + p.w) return p.a + (p.w > 0 ? ((x - px) / p.w) * (p.b - p.a) : 0);
        for (const [edge, t] of [[px, p.a], [px + p.w, p.b]]) {
          if (!near || Math.abs(edge - x) < near.d) near = { d: Math.abs(edge - x), t };
        }
      }
      return near ? near.t : it.day.m;
    }
    const d = x < it.x ? it.x - x : x - (it.x + it.w);
    if (!best || d < best.d) best = { d, t: x < it.x ? it.day.parts[0].a : it.day.parts[it.day.parts.length - 1].b };
  }
  return best ? best.t : Date.now();
}

function clampToPlay(t) {
  let best = null;
  for (const p of periods) {
    if (t >= p.a && t <= p.b) return t;
    for (const e of [p.a, p.b]) if (!best || Math.abs(e - t) < Math.abs(best - t)) best = e;
  }
  return best ?? t;
}

function width() {
  return canvas.clientWidth || 300;
}

// Zooms so that a stretch takes most of the strip, then scrolls it into the middle.
function bringIntoView(a, b) {
  const w = width();
  let lo = 4, hi = 400000;
  for (let i = 0; i < 40; i++) {
    const mid = Math.sqrt(lo * hi);
    dayWidth = mid;
    makeLayout();
    scroll = 0;
    if (timeToX(b) - timeToX(a) > w * 0.8) hi = mid;
    else lo = mid;
  }
  dayWidth = lo;
  makeLayout();
  scroll = 0;
  scroll = (timeToX(a) + timeToX(b)) / 2 - w / 2;
}

function fitView() {
  makeDays();
  if (range) bringIntoView(range.a, range.b);
  else makeLayout();
}

function zoomAt(sx, factor) {
  const t = xToTime(sx);
  const before = timeToX(t);
  dayWidth = Math.min(400000, Math.max(3, dayWidth * factor));
  makeLayout();
  scroll += timeToX(t) - before;
  drawStrip();
}

// The events on the strip that the playhead snaps to and the arrow keys step between.
let ticks = [];
// Where the last time label drawn ends, so that none overlap.
let labelEnd = -Infinity;

function drawStrip() {
  if (strip.hidden) return;
  const d = window.devicePixelRatio || 1;
  const w = width();
  const h = canvas.clientHeight || 78;
  if (canvas.width !== Math.round(w * d) || canvas.height !== Math.round(h * d)) {
    canvas.width = Math.round(w * d);
    canvas.height = Math.round(h * d);
  }
  const c = canvas.getContext("2d");
  c.setTransform(d, 0, 0, d, 0, 0);
  c.clearRect(0, 0, w, h);
  labelEnd = -Infinity;
  c.fillStyle = "rgba(255,255,255,0.04)";
  c.fillRect(0, 0, w, h);
  const top = 16, bottom = h - 18;
  const maxPlay = Math.max(...dayList.map((x) => x.play), 1);
  c.font = "11px system-ui, sans-serif";
  c.textBaseline = "middle";
  // The chosen stretch behind the bars.
  if (range) {
    const xa = timeToX(range.a), xb = timeToX(range.b);
    c.fillStyle = "rgba(255,210,90,0.13)";
    c.fillRect(xa, 0, Math.max(xb - xa, 1), h);
  }
  for (const it of layout) {
    if (it.x - scroll > w || it.x + it.w - scroll < 0) continue;
    const x0 = it.x - scroll;
    if (it.gap) {
      c.fillStyle = "rgba(255,255,255,0.35)";
      c.textAlign = "center";
      c.fillText("\u22ef", x0 + it.w / 2, (top + bottom) / 2 - 6);
      c.font = "9.5px system-ui, sans-serif";
      c.fillText(it.text, x0 + it.w / 2, (top + bottom) / 2 + 8);
      c.font = "11px system-ui, sans-serif";
      continue;
    }
    // The day's name above it, where it fits.
    if (it.w >= 46) {
      c.fillStyle = "rgba(238,241,247,0.75)";
      c.textAlign = "left";
      const label = it.w >= 90 ? dayName(it.day.m) : new Date(it.day.m).toLocaleDateString([], { day: "numeric", month: "short" });
      // It stays in sight while the day is, but never runs into the next day.
      const lw = c.measureText(label).width;
      const lx = Math.min(Math.max(x0, 0) + 2, x0 + it.w - lw - 4);
      if (lx >= x0 + 1 && lx >= 0) c.fillText(label, lx, 8);
    }
    c.fillStyle = "rgba(255,255,255,0.08)";
    c.fillRect(x0, top, 1, bottom - top);
    if (!it.parts) {
      // A bar as tall as the day's play.
      const bh = Math.max(2, ((bottom - top) * it.day.play) / maxPlay);
      c.fillStyle = "#6fd37a";
      c.fillRect(x0 + 1, bottom - bh, Math.max(it.w - 2, 1), bh);
      continue;
    }
    for (const p of it.parts) {
      const px = x0 + p.x;
      if (px > w || px + p.w < 0) continue;
      c.fillStyle = "#6fd37a";
      c.fillRect(px, top + 8, Math.max(p.w, 2), bottom - top - 16);
      hourTicks(c, p, px, top, bottom, w);
      if (p.gapAfter && it.w >= 500) {
        c.fillStyle = "rgba(255,255,255,0.45)";
        c.textAlign = "center";
        c.font = "9.5px system-ui, sans-serif";
        const gap = short(p.gapAfter).replace(" ", "");
        if (c.measureText(gap).width <= 24) c.fillText(gap, px + p.w + 13, (top + bottom) / 2);
        c.font = "11px system-ui, sans-serif";
      }
    }
  }
  // Events: deaths, portals, teleports, as ticks across the bars.
  ticks = [];
  const colors = { died: "#ff6b6b", dimension: "#b07cff", teleport: "#4fb3ff" };
  for (const r of allRows()) {
    if (r.k !== "B" || !colors[r.why]) continue;
    const x = timeToX(r.t);
    ticks.push(r.t);
    if (x < -2 || x > w + 2) continue;
    c.fillStyle = colors[r.why];
    c.fillRect(x - 1, top + 2, 2, bottom - top - 4);
  }
  for (const p of periods) ticks.push(p.a, p.b);
  ticks.sort((a, b) => a - b);
  if (dayWidth >= DETAIL) {
    const a = xToTime(0), b = xToTime(w);
    if (b - a < 14 * DAY) need(a, b);
  }
  // The stretch's edges, as handles, and the playhead.
  if (range) {
    for (const t of [range.a, range.b]) {
      const x = timeToX(t);
      c.fillStyle = "#ffd25a";
      c.fillRect(x - 1, 0, 2, h);
      c.fillRect(x - 4, top + 6, 8, bottom - top - 12);
    }
  }
  if (head != null) {
    const x = timeToX(head);
    c.fillStyle = "#ff9f1c";
    c.fillRect(x - 1, 0, 2, bottom);
    c.beginPath();
    c.arc(x, bottom, 5, 0, Math.PI * 2);
    c.fill();
    const label = clock(head);
    c.font = "600 11px system-ui, sans-serif";
    const tw = c.measureText(label).width;
    const lx = Math.min(Math.max(x - tw / 2 - 5, 0), w - tw - 10);
    c.fillStyle = "rgba(16,18,25,0.92)";
    c.fillRect(lx, h - 15, tw + 10, 15);
    c.fillStyle = "#ffc46b";
    c.textAlign = "left";
    c.fillText(label, lx + 5, h - 7);
  }
}

// Hour marks inside a login, as many as fit.
function hourTicks(c, p, px, top, bottom, w) {
  if (p.b <= p.a) return;
  const perMs = p.w / (p.b - p.a);
  const step = [5 * MIN, 15 * MIN, 30 * MIN, HOUR, 3 * HOUR, 6 * HOUR].find((s) => s * perMs >= 56);
  if (!step) return;
  const zone = new Date(p.a).getTimezoneOffset() * MIN;
  let t = Math.ceil((p.a - zone) / step) * step + zone;
  c.font = "9.5px system-ui, sans-serif";
  c.textAlign = "center";
  for (; t <= p.b; t += step) {
    const x = px + (t - p.a) * perMs;
    if (x < 0 || x > w) continue;
    c.fillStyle = "rgba(12,14,19,0.55)";
    c.fillRect(x, top + 8, 1, bottom - top - 16);
    const label = hourLabel(t);
    const lw = c.measureText(label).width;
    if (x - lw / 2 < labelEnd + 6) continue;
    labelEnd = x + lw / 2;
    c.fillStyle = "rgba(238,241,247,0.6)";
    c.fillText(label, x, bottom - 3);
  }
  c.font = "11px system-ui, sans-serif";
}

// ---- Putting it together ----------------------------------------------------------------------------

let current = null;
let drawing = false;
// Draws the strip, the path and the list, at most once a frame.
function render() {
  if (drawing) return;
  drawing = true;
  requestAnimationFrame(() => {
    drawing = false;
    drawStrip();
    liveChip.hidden = !online();
    liveChip.classList.toggle("on", pinned);
    if (!range) {
      rangeText.textContent = periods.length ? "" : "No history yet";
      show(null);
      return;
    }
    rangeText.textContent = `${dayName(range.a)} ${clock(range.a)} \u2013 ${pinned ? "now" : (midnight(range.a) === midnight(range.b) ? "" : dayName(range.b) + " ") + clock(range.b)}`;
    current = model(range.a, range.b);
    show(current);
    listEntries(current);
    need(range.a, range.b);
  });
}

function setHead(t, snap) {
  if (!range) return;
  t = Math.min(Math.max(t, range.a), range.b);
  if (snap) {
    const x = timeToX(t);
    const near = ticks.filter((k) => k >= range.a && k <= range.b).map((k) => [Math.abs(timeToX(k) - x), k]).sort((a, b) => a[0] - b[0])[0];
    if (near && near[0] <= SNAP) t = near[1];
  }
  head = t;
  following = pinned && head >= range.b - 1000;
  // Only the playhead moved: the path needn't be worked out again.
  drawStrip();
  if (current) {
    const at = placeAt(current.pieces, head);
    const track = JSON.parse(overlay.dataset.track || "{}");
    track.at = at ? { dim: `minecraft:${at.dim}`, x: at.x, z: at.z } : null;
    overlay.dataset.track = JSON.stringify(track);
    overlay.dataset.trackAt = String(head);
    overlay.dispatchEvent(new Event("track"));
  }
  markEntries();
}

// Pointers on the strip: drag to pan, drag a handle or the playhead, tap to seek or to choose a
// login, pinch or scroll to zoom.
const pointers = new Map();
let drag = null;
canvas.addEventListener("pointerdown", (e) => {
  canvas.setPointerCapture(e.pointerId);
  pointers.set(e.pointerId, e.offsetX);
  if (pointers.size === 2) {
    const [x0, x1] = [...pointers.values()];
    drag = { kind: "pinch", spread: Math.abs(x1 - x0) || 1 };
    return;
  }
  const x = e.offsetX;
  const near = (t) => t != null && Math.abs(timeToX(t) - x) <= 9;
  let kind = "pan";
  if (range && near(range.a)) kind = "a";
  else if (range && near(range.b)) kind = "b";
  else if (near(head)) kind = "head";
  drag = { kind, x0: x, scroll0: scroll, moved: 0 };
});
canvas.addEventListener("pointermove", (e) => {
  if (!pointers.has(e.pointerId) || !drag) {
    const x = e.offsetX;
    const edge = range && (Math.abs(timeToX(range.a) - x) <= 9 || Math.abs(timeToX(range.b) - x) <= 9);
    canvas.style.cursor = edge ? "ew-resize" : head != null && Math.abs(timeToX(head) - x) <= 9 ? "col-resize" : "grab";
    return;
  }
  pointers.set(e.pointerId, e.offsetX);
  if (drag.kind === "pinch") {
    const [x0, x1] = [...pointers.values()];
    const spread = Math.abs(x1 - x0) || 1;
    zoomAt((x0 + x1) / 2, spread / drag.spread);
    drag.spread = spread;
    return;
  }
  const x = e.offsetX;
  drag.moved = Math.max(drag.moved, Math.abs(x - drag.x0));
  if (drag.kind === "pan") {
    scroll = drag.scroll0 - (x - drag.x0);
    drawStrip();
  } else if (drag.kind === "head") {
    pinned = false;
    setHead(xToTime(x), true);
    liveChip.classList.toggle("on", pinned);
  } else {
    const t = xToTime(x);
    if (drag.kind === "a") range.a = Math.min(t, range.b - 1000);
    else {
      range.b = Math.max(t, range.a + 1000);
      pinned = false;
    }
    if (head != null) head = Math.min(Math.max(head, range.a), range.b);
    render();
  }
});
function release(e) {
  if (!pointers.has(e.pointerId)) return;
  pointers.delete(e.pointerId);
  if (drag && drag.kind === "pan" && drag.moved < 4 && e.type === "pointerup") {
    const t = xToTime(e.offsetX);
    if (range && t >= range.a && t <= range.b) {
      pinned = false;
      setHead(t, true);
    } else {
      // A login outside the stretch: it becomes the stretch.
      const p = periods.find((q) => t >= q.a && t <= q.b) || periods.reduce((best, q) => (!best || Math.min(Math.abs(q.a - t), Math.abs(q.b - t)) < Math.min(Math.abs(best.a - t), Math.abs(best.b - t)) ? q : best), null);
      if (p) {
        range = { a: p.a, b: p.b };
        pinned = p === latest() && online();
        head = Math.min(Math.max(t, p.a), p.b);
        render();
        need(p.a, p.b).then(() => {
          const at = placeAt(model(range.a, range.b).pieces, head);
          if (at) goto(at);
        });
      }
    }
    liveChip.classList.toggle("on", pinned);
  }
  if (pointers.size === 0) drag = null;
}
canvas.addEventListener("pointerup", release);
canvas.addEventListener("pointercancel", release);
canvas.addEventListener("wheel", (e) => {
  e.preventDefault();
  if (Math.abs(e.deltaX) > Math.abs(e.deltaY)) {
    scroll += e.deltaX;
    drawStrip();
  } else {
    zoomAt(e.offsetX, Math.exp(-e.deltaY * 0.0015));
  }
}, { passive: false });
canvas.addEventListener("keydown", (e) => {
  if (!range || (e.key !== "ArrowLeft" && e.key !== "ArrowRight")) return;
  e.preventDefault();
  const inside = ticks.filter((k) => k >= range.a && k <= range.b);
  const now = head ?? range.a;
  const next = e.key === "ArrowRight" ? inside.find((k) => k > now + 500) : [...inside].reverse().find((k) => k < now - 500);
  pinned = false;
  setHead(next ?? (e.key === "ArrowRight" ? range.b : range.a), false);
  liveChip.classList.toggle("on", pinned);
});
liveChip.addEventListener("click", () => {
  const p = latest();
  if (!p) return;
  pinned = true;
  following = true;
  range = { a: range ? Math.min(range.a, p.a) : p.a, b: p.b };
  head = p.b;
  bringIntoView(range.a, range.b);
  render();
});
document.getElementById("tl-close").addEventListener("click", () => {
  playerPick.value = "";
  choose("");
});
new ResizeObserver(() => drawStrip()).observe(canvas);

// A click or tap on the path on the map: the viewer says when that was.
overlay.addEventListener("track-seek", () => {
  const t = Number(overlay.dataset.trackSeek);
  if (!Number.isFinite(t)) return;
  pinned = false;
  setHead(t, false);
  liveChip.classList.toggle("on", pinned);
});

// A line just recorded, from the viewer's stream of events.
overlay.addEventListener("history", () => {
  let data;
  try {
    data = JSON.parse(overlay.dataset.history || "{}");
  } catch {
    return;
  }
  if (!name || (data.name || "").toLowerCase() !== name.toLowerCase()) {
    if (data.name && !players.some((p) => p.name === data.name)) loadPlayers();
    return;
  }
  const r = parse(data.line || "");
  if (!r) return;
  const day = utcDay(r.t);
  if (!days.has(day)) days.set(day, []);
  days.get(day).push(r);
  const p = latest();
  const wasEnd = p ? p.b : null;
  if (r.k === "P") {
    if (p && p.open && r.t - p.b <= GAP) p.b = Math.max(p.b, r.t);
    else periods.push({ a: r.t, b: r.t, open: true });
  } else if (r.why === "offline" && p) {
    p.open = false;
  }
  makeDays();
  makeLayout();
  if (pinned && range && wasEnd != null && range.b >= wasEnd - 1000) {
    const q = latest();
    range.b = q.b;
    if (following) head = q.b;
  } else if (!range && latest()) {
    range = defaultRange();
    head = range.b;
  }
  render();
});

// ---- The panel ----------------------------------------------------------------------------------------

function signedInAs(n) {
  const me = document.getElementById("me").textContent || "";
  return document.body.classList.contains("signed-in") && me.toLowerCase() === (n || "").toLowerCase();
}

async function loadPlayers() {
  const r = await fetch("/api/history", { cache: "no-store" }).catch(() => null);
  const json = r && r.ok ? await r.json().catch(() => ({})) : {};
  players = json.players || [];
  count.textContent = String(players.length);
  const before = playerPick.value;
  playerPick.replaceChildren(new Option("Choose a player", ""));
  for (const p of players) playerPick.append(new Option(p.name, p.name));
  if (players.some((p) => p.name === before)) playerPick.value = before;
}

async function loadWaypoints() {
  const r = await fetch("/api/waypoints", { cache: "no-store" }).catch(() => null);
  waypoints = r && r.ok ? await r.json().catch(() => []) : [];
}

playerPick.addEventListener("change", () => choose(playerPick.value));

async function forget(path, question) {
  if (!confirm(question)) return false;
  const r = await fetch(path, { method: "DELETE", credentials: "same-origin" }).catch(() => null);
  if (!r || !r.ok) {
    const why = r ? await r.json().catch(() => ({})) : {};
    alert(why.message || "That didn\u2019t work.");
    return false;
  }
  return true;
}
document.getElementById("history-forget-days").addEventListener("click", async () => {
  if (!range) return;
  // Only days that have a file: the stretch may span days without play.
  const have = (players.find((p) => p.name === name) || {}).days || [];
  const list = [];
  for (let t = Date.parse(utcDay(range.a)); t <= range.b; t += DAY) if (have.includes(utcDay(t))) list.push(utcDay(t));
  if (!list.length) return;
  if (!confirm(`Delete your history of ${list.join(", ")} (whole days, UTC)? It can't be brought back.`)) return;
  for (const d of list) {
    const r = await fetch(`/api/history/${d}`, { method: "DELETE", credentials: "same-origin" }).catch(() => null);
    if (!r || !r.ok) {
      alert("That didn\u2019t work.");
      break;
    }
  }
  await loadPlayers();
  choose(players.some((p) => p.name === name) ? name : "");
});
document.getElementById("history-forget-all").addEventListener("click", async () => {
  if (!(await forget("/api/history", "Delete all of your location history? It can't be brought back."))) return;
  await loadPlayers();
  playerPick.value = "";
  choose("");
});

// Signing in or out changes whether the delete buttons show.
new MutationObserver(() => {
  mine.hidden = !(name && signedInAs(name));
}).observe(document.body, { attributes: true, attributeFilter: ["class"] });

// The panel loads its list when first opened, and again each time.
// The page folds it on the same click, after this runs.
document.getElementById("history-toggle").addEventListener("click", () => setTimeout(() => {
  if (!document.getElementById("history").classList.contains("collapsed")) {
    loadPlayers();
    loadWaypoints().then(() => range && render());
  }
}));
// Online status changes with time alone.
setInterval(() => {
  if (name) {
    liveChip.hidden = !online();
    if (!online() && pinned) {
      pinned = false;
      liveChip.classList.remove("on");
    }
  }
}, 5000);
loadPlayers();
loadWaypoints();
