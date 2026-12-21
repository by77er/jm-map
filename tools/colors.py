#!/usr/bin/env python3
"""Writes src/colors.txt, the colours for drawing uploaded chunks (see src/colors.rt).

Usage: tools/colors.py <map-mod>/shared/colors.json > src/colors.txt

The colours are plain averages of the game's textures, rounded down, which map-mod exports.
JourneyMap starts from the same ones, so uploaded land meets its tiles without a seam."""
import json
import sys

# It multiplies these leaves by their fixed tint twice.
TWICE = {"birch_leaves": "80a755", "spruce_leaves": "619961"}


def parts(color):
    return [int(color[i:i + 2], 16) for i in (0, 2, 4)]


def times(color, tint):
    """One colour times another, to the nearest whole number."""
    return "".join(f"{(a * b * 2 + 255) // 510:02x}" for a, b in zip(parts(color), parts(tint)))


def differs(a, b):
    """Whether two colours, with their tints, look different."""
    return b is None or a[6:] != b[6:] or any(abs(x - y) > 1 for x, y in zip(parts(a), parts(b)))


data = json.load(open(sys.argv[1]))
letters = {"grass": " g", "foliage": " f", "dry_foliage": " d"}
out = {}
for state, b in data["blocks"].items():
    name = state.removeprefix("minecraft:")
    plain = name.split("[")[0]
    color = b["color"]
    if plain in TWICE:
        if "fixed" in b:
            color = times(times(color, TWICE[plain]), TWICE[plain])
        else:
            color = times(color, TWICE[plain])
    elif "fixed" in b:
        color = times(color, b["fixed"])
    elif plain.endswith("_leaves") and b.get("tint") == "foliage":
        # 0.8, which is what it gives leaves that the biome colours.
        color = times(color, "cccccc")
    out[name] = color + letters.get(b.get("tint"), "")
for name in sorted(out):
    # A state that looks like its plain name needs no line.
    if "[" not in name or differs(out[name], out.get(name.split("[")[0])):
        print("b", name, out[name])
for name, t in sorted(data["biomes"].items()):
    print("t", name.removeprefix("minecraft:"), t["grass"], t["foliage"], t["dry_foliage"], t["water"])
