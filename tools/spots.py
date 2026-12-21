#!/usr/bin/env python3
"""The screenshot log: minecraft-coordinates.json, and the Markdown page made from it.

  spots.py render             check the JSON and write the Markdown beside it
  spots.py add '<entry>'      add one screenshot (a JSON object), then render

The JSON is the source: {"instance": ..., "folder": ..., "screenshots": [entry, ...]}, where an
entry is {"screenshot", "dimension", "biome", "x", "y", "z", "notes"}. A screenshot that shows no
coordinates has only "screenshot" and "notes". Biome is null when it isn't shown.

COORDS_FILE overrides where the JSON is. Nothing is written unless every entry is valid.
"""
import json
import os
import re
import sys
from pathlib import Path

LOG = Path(os.environ.get("COORDS_FILE", "/mnt/c/Users/bit/Claude/minecraft-coordinates.json"))
DIMENSIONS = ("Overworld", "Nether", "End")
PLACED = {"screenshot", "dimension", "biome", "x", "y", "z", "notes"}
UNPLACED = {"screenshot", "notes"}


def problems(log):
    if not isinstance(log, dict) or not isinstance(log.get("screenshots"), list):
        return ['the log needs a "screenshots" list']
    out = [f'"{k}" must be text' for k in ("instance", "folder") if not isinstance(log.get(k), str)]
    seen = set()
    for i, e in enumerate(log["screenshots"]):
        if not isinstance(e, dict):
            out.append(f"entry {i}: not an object")
            continue
        name = e.get("screenshot")
        at = f"entry {i} ({name})"
        if set(e) not in (PLACED, UNPLACED):
            out.append(f"{at}: fields must be {sorted(PLACED)}, or only {sorted(UNPLACED)}")
            continue
        if not isinstance(name, str) or not re.fullmatch(r"\d{4}-\d\d-\d\d_\d\d\.\d\d\.\d\d(_\d+)?", name):
            out.append(f"{at}: the screenshot's name should look like 2026-12-20_19.46.18")
        elif name in seen:
            out.append(f"{at}: listed twice")
        else:
            seen.add(name)
        if not isinstance(e["notes"], str) or "\n" in e["notes"]:
            out.append(f"{at}: notes must be one line of text")
        if set(e) == PLACED:
            if e["dimension"] not in DIMENSIONS:
                out.append(f"{at}: dimension must be one of {DIMENSIONS}")
            if e["biome"] is not None and not isinstance(e["biome"], str):
                out.append(f"{at}: biome must be text or null")
            for axis, limit in (("x", 30_000_000), ("y", 4096), ("z", 30_000_000)):
                if type(e[axis]) is not int or abs(e[axis]) > limit:
                    out.append(f"{at}: {axis} must be a whole number within {limit}")
    return out


def markdown(log):
    cell = lambda s: s.replace("|", "\\|")
    lines = [
        "<!-- Made from minecraft-coordinates.json by jm-map's tools/spots.py. Edit the JSON, not this file. -->",
        "",
        "# Minecraft coordinates",
        "",
        f"Logged from screenshots in the Prism instance **{log['instance']}**",
        f"(`{log['folder']}`).",
        "",
        "Only screenshots showing coordinates (F3 screen, Sodium Extra HUD, or chat) are in the table."
        " Nether rows include the Overworld equivalent (×8).",
        "",
        "| Screenshot | Dimension | Biome | X | Y | Z | Notes |",
        "|---|---|---|---|---|---|---|",
    ]
    for e in log["screenshots"]:
        if "x" in e:
            lines.append(
                f"| {e['screenshot']} | {e['dimension']} | {cell(e['biome'] or '—')} "
                f"| {e['x']} | {e['y']} | {e['z']} | {cell(e['notes'])} |"
            )
    lines += ["", "## Screenshots without coordinates", ""]
    lines += [f"- {e['screenshot']}: {e['notes']}" for e in log["screenshots"] if "x" not in e]
    return "\n".join(lines) + "\n"


def replace(path, text):
    """Swaps the file in whole, so the map server never reads half of it."""
    new = path.with_name(path.name + ".new")
    new.write_text(text, encoding="utf-8", newline="\n")
    os.replace(new, path)


def main(args):
    if args[:1] not in (["render"], ["add"]) or len(args) != (2 if args[0] == "add" else 1):
        sys.exit(__doc__)
    log = json.loads(LOG.read_text(encoding="utf-8"))
    if args[0] == "add":
        log["screenshots"].append(json.loads(args[1]))
    bad = problems(log)
    if bad:
        sys.exit("nothing written:\n  " + "\n  ".join(bad))
    if args[0] == "add":
        log["screenshots"].sort(key=lambda e: e["screenshot"])
        replace(LOG, json.dumps(log, ensure_ascii=False, indent=2) + "\n")
    replace(LOG.with_suffix(".md"), markdown(log))
    print(f"{len(log['screenshots'])} screenshots, {sum('x' in e for e in log['screenshots'])} with coordinates")


if __name__ == "__main__":
    main(sys.argv[1:])
