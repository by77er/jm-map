// The signed-in part of the page: adding, changing and deleting waypoints. Anybody can see them;
// only friends signed in with a link from the mod can change them. The map itself (Rust) draws
// them, from /api/waypoints and the live stream, so this only sends changes and shows the form.
const box = document.getElementById("account");
const dialog = document.getElementById("wp-form");
const form = dialog.querySelector("form");
const fields = form.elements;
const problem = document.getElementById("wp-problem");
const COLORS = ["#e0a030", "#4fb3ff", "#6fd37a", "#ff6b6b", "#c58cff", "#ffd84a", "#4ad3c8", "#ff9ad5"];
let editing = null;

async function send(method, path, body) {
  const r = await fetch(path, {
    method,
    headers: body ? { "Content-Type": "application/json" } : {},
    body: body ? JSON.stringify(body) : undefined,
    credentials: "same-origin",
  });
  if (r.ok) return null;
  if (r.status === 401) signedOut();
  const why = await r.json().catch(() => ({}));
  return why.message || `That didn\u2019t work (${r.status}).`;
}

function signedOut() {
  document.body.classList.remove("signed-in");
  box.hidden = true;
  if (dialog.open) dialog.close();
}

function open(w) {
  editing = w ? w.id : null;
  // The middle of the map, once it has settled; until then, the place in the address (after its view, if it names one).
  const stage = { ...document.getElementById("stage").dataset };
  if (stage.x === undefined) [stage.x, stage.z] = location.hash.slice(1).split("/").pop().split(",");
  dialog.querySelector("h2").textContent = w ? "Change waypoint" : "New waypoint";
  fields.name.value = w ? w.name : "";
  fields.color.value = w ? `#${w.color}` : COLORS[Math.floor(Math.random() * COLORS.length)];
  fields.x.value = w ? w.x : stage.x || 0;
  fields.y.value = w && w.y != null ? w.y : "";
  fields.z.value = w ? w.z : stage.z || 0;
  fields.dimension.value = w ? w.dimension : stage.dim || "minecraft:overworld";
  problem.textContent = "";
  dialog.showModal();
  fields.name.focus();
}

form.addEventListener("submit", async (e) => {
  e.preventDefault();
  const y = fields.y.value.trim();
  const body = {
    name: fields.name.value.trim(),
    color: fields.color.value.slice(1).toLowerCase(),
    dimension: fields.dimension.value,
    x: Number(fields.x.value),
    z: Number(fields.z.value),
  };
  if (y !== "") body.y = Number(y);
  const why = editing ? await send("PUT", `/api/waypoints/${editing}`, body) : await send("POST", "/api/waypoints", body);
  if (why) problem.textContent = why;
  else dialog.close();
});

document.getElementById("wp-add").addEventListener("click", () => open(null));
document.getElementById("wp-cancel").addEventListener("click", () => dialog.close());
document.getElementById("sign-out").addEventListener("click", async () => {
  await send("POST", "/api/account/sign-out", { everywhere: false });
  signedOut();
});
document.getElementById("info").addEventListener("click", async (e) => {
  const edit = e.target.closest("[data-wp-edit]");
  if (edit) {
    open(JSON.parse(edit.dataset.wpEdit));
    return;
  }
  const gone = e.target.closest("[data-wp-delete]");
  if (gone && confirm(`Delete the waypoint \u201c${gone.dataset.wpName}\u201d for everybody?`)) {
    const why = await send("DELETE", `/api/waypoints/${gone.dataset.wpDelete}`);
    if (why) alert(why);
  }
});

const me = await fetch("/api/account/me", { credentials: "same-origin" }).catch(() => null);
const { name } = me && me.ok ? await me.json().catch(() => ({})) : {};
if (name) {
  document.getElementById("me").textContent = name;
  document.body.classList.add("signed-in");
  box.hidden = false;
}
