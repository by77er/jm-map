// The History panel: where a player who shares their location went on a day. The server keeps a
// file a day for each (src/history.rt); this reads one, splits it into pieces where the path broke,
// finds where they stayed, and lists that. The map itself (Rust) draws the path, from what this
// leaves on the overlay; anyone may look, and a friend signed in may delete their own.
const overlay = document.getElementById("overlay");
const playerPick = document.getElementById("history-player");
const dayPick = document.getElementById("history-day");
const scrub = document.getElementById("history-scrub");
const slider = document.getElementById("history-at");
const timeText = document.getElementById("history-time");
const list = document.getElementById("history-list");
const note = document.getElementById("history-note");
const mine = document.getElementById("history-mine");
const count = document.getElementById("history-count");

// Staying within this many blocks for this long is a visit.
const NEAR = 32;
const STAY = 5 * 60 * 1000;
// A gap this long between two places breaks the path even without a break line: the server
// stopped, say. It keeps a place at least once a minute.
const GAP = 2 * 60 * 1000;
const DIMS = { overworld: "Overworld", the_nether: "Nether", the_end: "End" };
const ENTERED = { overworld: "back in the Overworld", the_nether: "entered the Nether", the_end: "entered the End" };

let players = [];
let points = []; // every place of the day, in time order: {t, dim, x, y, z}
let pieces = [];
let refresh = null;

const time = (t) => new Date(t).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
const xyz = (p) => `${p.x}, ${p.y}, ${p.z}`;
const dimName = (d) => DIMS[d] || d;

function show(track, at) {
  overlay.dataset.track = JSON.stringify(track);
  overlay.dataset.trackAt = at == null ? "" : String(at);
  overlay.dispatchEvent(new Event("track"));
}

function goto(p) {
  overlay.dataset.goto = `minecraft:${p.dim},${p.x},${p.z}`;
  overlay.dispatchEvent(new Event("goto"));
}

// The day's lines as pieces of path, the marks where it broke, and a list of what happened.
function read(text) {
  const rows = text.split("\n").map((l) => l.trim().split(" ")).filter((r) => (r[0] === "P" && r.length === 6) || (r[0] === "B" && r.length === 3));
  const out = { pieces: [], marks: [], items: [] };
  let piece = null;
  let last = null;
  let broke = null; // {t, why, from}
  for (const r of rows) {
    if (r[0] === "B") {
      if (last && !broke) broke = { t: Number(r[1]), why: r[2], from: last };
      piece = null;
      continue;
    }
    const p = { t: Number(r[1]), dim: r[2], x: Number(r[3]), y: Number(r[4]), z: Number(r[5]) };
    if (!Number.isFinite(p.t) || [p.x, p.y, p.z].some((n) => !Number.isFinite(n))) continue;
    if (last && !broke && (p.t - last.t > GAP || p.dim !== last.dim)) broke = { t: last.t, why: p.dim !== last.dim ? "dimension" : "offline", from: last };
    if (broke) {
      const { why, from } = broke;
      if (why === "offline") {
        out.marks.push({ kind: "offline", dim: from.dim, x: from.x, z: from.z });
        out.items.push({ t: broke.t, text: `offline ${time(broke.t)}\u2013${time(p.t)}`, at: from });
      } else if (why === "died") {
        out.marks.push({ kind: "died", dim: from.dim, x: from.x, z: from.z });
        out.items.push({ t: broke.t, text: `died at ${xyz(from)}`, sub: `${dimName(from.dim)} \u00b7 ${time(broke.t)}`, at: from });
      } else if (why === "dimension") {
        out.marks.push({ kind: "dimension", dim: from.dim, x: from.x, z: from.z }, { kind: "dimension", dim: p.dim, x: p.x, z: p.z });
        out.items.push({ t: p.t, text: `${ENTERED[p.dim] || "entered " + p.dim} ${time(p.t)}`, sub: `at ${xyz(p)}`, at: p });
      } else {
        out.marks.push({ kind: "teleport", dim: from.dim, x: from.x, z: from.z }, { kind: "teleport", dim: p.dim, x: p.x, z: p.z });
        out.items.push({ t: p.t, text: `teleported ${time(p.t)}`, sub: `to ${xyz(p)} \u00b7 ${dimName(p.dim)}`, at: p });
      }
      broke = null;
      piece = null;
    }
    if (!piece) {
      piece = { dim: p.dim, pts: [] };
      out.pieces.push(piece);
    }
    piece.pts.push(p);
    last = p;
  }
  if (broke && broke.why === "offline") {
    out.marks.push({ kind: "offline", dim: broke.from.dim, x: broke.from.x, z: broke.from.z });
    out.items.push({ t: broke.t, text: `offline from ${time(broke.t)}`, at: broke.from });
  } else if (broke && broke.why === "died") {
    out.marks.push({ kind: "died", dim: broke.from.dim, x: broke.from.x, z: broke.from.z });
    out.items.push({ t: broke.t, text: `died at ${xyz(broke.from)}`, sub: `${dimName(broke.from.dim)} \u00b7 ${time(broke.t)}`, at: broke.from });
  }
  // Visits: a run of places all within NEAR blocks of where it began, for at least STAY.
  for (const piece of out.pieces) {
    const pts = piece.pts;
    let i = 0;
    while (i < pts.length) {
      let j = i;
      while (j + 1 < pts.length && Math.hypot(pts[j + 1].x - pts[i].x, pts[j + 1].z - pts[i].z) <= NEAR) j++;
      if (pts[j].t - pts[i].t >= STAY) {
        const run = pts.slice(i, j + 1);
        const mid = { dim: piece.dim, x: Math.round(run.reduce((s, p) => s + p.x, 0) / run.length), y: Math.round(run.reduce((s, p) => s + p.y, 0) / run.length), z: Math.round(run.reduce((s, p) => s + p.z, 0) / run.length) };
        const minutes = Math.round((pts[j].t - pts[i].t) / 60000);
        out.items.push({ t: pts[i].t, text: `stayed ${time(pts[i].t)}\u2013${time(pts[j].t)}`, sub: `${xyz(mid)} \u00b7 ${dimName(piece.dim)} \u00b7 ${minutes} min`, at: mid });
        i = j + 1;
      } else {
        i++;
      }
    }
  }
  out.items.sort((a, b) => a.t - b.t);
  return out;
}

function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text != null) e.textContent = text;
  return e;
}

function listItems(items) {
  list.replaceChildren();
  for (const item of items) {
    const button = el("button", "place");
    button.type = "button";
    const words = el("span", "place-text");
    words.append(el("span", "place-name", item.text));
    if (item.sub) words.append(el("span", "place-xyz", item.sub));
    button.append(words);
    button.addEventListener("click", () => goto(item.at));
    const li = el("li");
    li.append(button);
    list.append(li);
  }
  if (!items.length && points.length) list.append(el("li", "place-empty", "Nothing but moving about"));
}

function setAt(i) {
  const p = points[i];
  if (!p) return;
  timeText.textContent = `${time(p.t)} \u00b7 ${dimName(p.dim)} ${p.x}, ${p.z}`;
  overlay.dataset.trackAt = String(p.t);
  overlay.dispatchEvent(new Event("track"));
}

function signedInAs(name) {
  const me = document.getElementById("me").textContent || "";
  return document.body.classList.contains("signed-in") && me.toLowerCase() === (name || "").toLowerCase();
}

async function load(keepPlace) {
  clearTimeout(refresh);
  const name = playerPick.value;
  const day = dayPick.value;
  mine.hidden = !(name && signedInAs(name));
  if (!name || !day) {
    points = [];
    pieces = [];
    scrub.hidden = true;
    list.replaceChildren();
    note.hidden = false;
    show({ pieces: [], marks: [] }, null);
    return;
  }
  const r = await fetch(`/api/history/${encodeURIComponent(name)}/${day}.txt`, { cache: "no-store" }).catch(() => null);
  const text = r && r.ok ? await r.text() : "";
  if (playerPick.value !== name || dayPick.value !== day) return;
  const track = read(text);
  const wasAtEnd = Number(slider.value) >= Number(slider.max);
  points = track.pieces.flatMap((p) => p.pts.map((q) => ({ ...q, dim: p.dim })));
  pieces = track.pieces;
  note.hidden = points.length > 0;
  if (!points.length) note.textContent = "Nothing on this day.";
  scrub.hidden = !points.length;
  slider.max = String(Math.max(points.length - 1, 0));
  if (!keepPlace || wasAtEnd) slider.value = slider.max;
  const at = points[Number(slider.value)];
  show({ pieces: track.pieces.map((p) => ({ dim: `minecraft:${p.dim}`, pts: p.pts.map((q) => [q.t, q.x, q.z]) })), marks: track.marks.map((m) => ({ ...m, dim: `minecraft:${m.dim}` })) }, at ? at.t : null);
  if (at) setAt(Number(slider.value));
  listItems(track.items);
  if (!keepPlace && points.length) goto(points[points.length - 1]);
  // Today's keeps growing.
  if (day === new Date().toISOString().slice(0, 10)) refresh = setTimeout(() => load(true), 30000);
}

function fillDays(keep) {
  const player = players.find((p) => p.name === playerPick.value);
  const before = dayPick.value;
  dayPick.replaceChildren();
  for (const d of player ? player.days : []) dayPick.append(new Option(d, d));
  dayPick.disabled = !player;
  if (keep && player && player.days.includes(before)) dayPick.value = before;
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
  fillDays(true);
}

playerPick.addEventListener("change", () => {
  fillDays(false);
  load(false);
});
dayPick.addEventListener("change", () => load(false));
slider.addEventListener("input", () => setAt(Number(slider.value)));

async function forget(path, question) {
  if (!confirm(question)) return;
  const r = await fetch(path, { method: "DELETE", credentials: "same-origin" }).catch(() => null);
  if (!r || !r.ok) {
    const why = r ? await r.json().catch(() => ({})) : {};
    alert(why.message || "That didn\u2019t work.");
    return;
  }
  await loadPlayers();
  load(false);
}
document.getElementById("history-forget-day").addEventListener("click", () =>
  forget(`/api/history/${dayPick.value}`, `Delete your history of ${dayPick.value}? It can't be brought back.`));
document.getElementById("history-forget-all").addEventListener("click", () =>
  forget("/api/history", "Delete all of your location history? It can't be brought back."));

// Signing in or out changes whether the delete buttons show.
new MutationObserver(() => {
  mine.hidden = !(playerPick.value && signedInAs(playerPick.value));
}).observe(document.body, { attributes: true, attributeFilter: ["class"] });

// The panel loads its list when first opened, and again each time.
// The page folds it on the same click, after this runs.
document.getElementById("history-toggle").addEventListener("click", () => setTimeout(() => {
  if (!document.getElementById("history").classList.contains("collapsed")) loadPlayers();
}));
loadPlayers();
