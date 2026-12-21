#!/usr/bin/env python3
"""Writes src/colors.txt, the colours for drawing uploaded chunks (see src/colors.rt).

Usage: tools/colors.py <map-mod>/shared/colors.json > src/colors.txt

The colours are plain averages of the game's textures, rounded down, which map-mod exports.
JourneyMap starts from the same ones, so uploaded land meets its tiles without a seam. Where a block's
look isn't the average of its textures, such as a chest's, tools/measured.txt has the colour that it had
in JourneyMap's pictures of a test world: a block or one of its states, and the colour."""
import json
import os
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
measured = {}
with open(os.path.join(os.path.dirname(__file__), "measured.txt")) as f:
    for line in f:
        name, color = line.split()
        measured[name] = color
# It shows some biomes' tints a shade off.
TINTS = {"88bb67": "88bb66", "6ba941": "6ba940", "64a948": "63a948"}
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
    if color_seen := measured.get(name, measured.get(plain)):
        out[name] = color_seen
        continue
    out[name] = color + letters.get(b.get("tint"), "")
for name in sorted(out):
    # A state that looks like its plain name needs no line.
    if "[" not in name or differs(out[name], out.get(name.split("[")[0])):
        print("b", name, out[name])
for name, t in sorted(data["biomes"].items()):
    print("t", name.removeprefix("minecraft:"), *(TINTS.get(t[k], t[k]) for k in ("grass", "foliage", "dry_foliage", "water")))
