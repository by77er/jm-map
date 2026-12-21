// Signs this browser in with the secret after # in the link that the mod opened. The secret is
// taken out of the address at once, so it stays out of history and bookmarks; browsers never send
// what follows # to any server. Only the button uses the link up, so a link preview can't.
const state = document.getElementById("sign-in-state");
const go = document.getElementById("sign-in-go");
const secret = location.hash.slice(1);
history.replaceState(null, "", location.pathname);
if (!secret) {
  state.textContent = "This link has no sign-in in it. Ask the mod for a new one.";
} else {
  go.hidden = false;
  go.addEventListener("click", async () => {
    go.disabled = true;
    try {
      const r = await fetch("/api/account/sign-in", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ secret }),
        credentials: "same-origin",
      });
      if (r.ok) {
        const me = await r.json();
        state.textContent = `Signed in as ${me.name}. You can add and change waypoints now.`;
        go.hidden = true;
        setTimeout(() => location.replace("/"), 1500);
        return;
      }
      const why = await r.json().catch(() => ({}));
      state.textContent = why.message || "That didn\u2019t work. Ask the mod for a new link.";
      go.hidden = true;
    } catch {
      state.textContent = "The map can\u2019t be reached. Try again in a moment.";
      go.disabled = false;
    }
  });
}
