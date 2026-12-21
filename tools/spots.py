#!/usr/bin/env python3
"""Checks and adds to the screenshot log, minecraft-coordinates.json, which the map reads.

  spots.py check              check every entry
  spots.py add '<entry>'      add one screenshot (a JSON object)

The log is {"instance": ..., "folder": ..., "screenshots": [entry, ...]}, where an
entry is {"screenshot", "dimension", "x", "y", "z", "notes"}. A screenshot that shows no
coordinates has only "screenshot" and "notes".

COORDS_FILE says where the JSON is, from the environment or ~/.config/jm-map/env. Nothing is written unless every entry is valid.
"""
import json
import os
import re
import sys
from pathlib import Path



def log_path():
    """COORDS_FILE, from the environment or else from the map's own settings, ~/.config/jm-map/env."""
    if os.environ.get("COORDS_FILE"):
        return os.environ["COORDS_FILE"]
    try:
        for line in Path("~/.config/jm-map/env").expanduser().read_text().splitlines():
            if line.startswith("COORDS_FILE="):
                return line.split("=", 1)[1].strip().strip('"')
    except OSError:
        pass
    sys.exit("Set COORDS_FILE to the screenshot log, minecraft-coordinates.json, here or in ~/.config/jm-map/env.")


LOG = Path(log_path())
DIMENSIONS = ("Overworld", "Nether", "End")
PLACED = {"screenshot", "dimension", "x", "y", "z", "notes"}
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
            for axis, limit in (("x", 30_000_000), ("y", 4096), ("z", 30_000_000)):
                if type(e[axis]) is not int or abs(e[axis]) > limit:
                    out.append(f"{at}: {axis} must be a whole number within {limit}")
    return out


def replace(path, text):
    """Swaps the file in whole, so the map server never reads half of it."""
    new = path.with_name(path.name + ".new")
    new.write_text(text, encoding="utf-8", newline="\n")
    os.replace(new, path)


def main(args):
    if args[:1] not in (["check"], ["add"]) or len(args) != (2 if args[0] == "add" else 1):
        sys.exit(__doc__)
    log = json.loads(LOG.read_text(encoding="utf-8"))
    if args[0] == "add":
        log["screenshots"].append(json.loads(args[1]))
    bad = problems(log)
    if bad:
        sys.exit("not valid, nothing written:\n  " + "\n  ".join(bad))
    if args[0] == "add":
        log["screenshots"].sort(key=lambda e: e["screenshot"])
        replace(LOG, json.dumps(log, ensure_ascii=False, indent=2) + "\n")
    print(f"{len(log['screenshots'])} screenshots, {sum('x' in e for e in log['screenshots'])} with coordinates")


if __name__ == "__main__":
    main(sys.argv[1:])
