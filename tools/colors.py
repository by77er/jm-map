#!/usr/bin/env python3
"""Writes src/colors.txt, the colours for drawing uploaded chunks (see src/colors.rt).

Usage: tools/colors.py <map-mod>/shared/colors.json > src/colors.txt

The colours are averages of the game's textures, which map-mod exports. A few blocks are changed to
what JourneyMap paints them as, measured from its tiles, so that uploaded land meets its tiles
without a seam."""
import json
import sys

# Measured from JourneyMap 6.0.12's tiles.
MEASURED = {
    "oak_log": "907346",
    "birch_log": "c0b286",
    # It multiplies these leaves by their fixed tint twice.
    "birch_leaves": "21370e",
    "spruce_leaves": "132f13",
}
# It paints leaves darker than their texture.
LEAVES = 0.8


def differs(a, b):
    """Whether two colours, with their tints, look different."""
    if b is None or a[6:] != b[6:]:
        return True
    return max(abs(int(a[i:i + 2], 16) - int(b[i:i + 2], 16)) for i in (0, 2, 4)) > 6


data = json.load(open(sys.argv[1]))
blocks = data["blocks"]
letters = {"grass": " g", "foliage": " f", "dry_foliage": " d"}
out = {}
for state, b in blocks.items():
    name = state.removeprefix("minecraft:")
    color = b["color"]
    plain = name.split("[")[0]
    if plain.endswith("_leaves"):
        color = "".join(f"{int(int(color[i:i + 2], 16) * LEAVES):02x}" for i in (0, 2, 4))
    if name == plain or plain.endswith("_leaves"):
        color = MEASURED.get(plain, color)
    out[name] = color + letters.get(b.get("tint"), "")
for name in sorted(out):
    # A state that looks like its plain name needs no line.
    if "[" not in name or differs(out[name], out.get(name.split("[")[0])):
        print("b", name, out[name])
for name, t in sorted(data["biomes"].items()):
    print("t", name.removeprefix("minecraft:"), t["grass"], t["foliage"], t["dry_foliage"], t["water"])
