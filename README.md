# jm-map

A live web map of a Minecraft world, built from the tiles that
[JourneyMap](https://www.curseforge.com/minecraft/mc-mods/journeymap) saves as you play. It runs at
[map.bitcru.sh](https://map.bitcru.sh).

- Overworld, Nether and End, with JourneyMap's day, night, topographic, biome and cave views
- One dimension laid over the other, at the Nether's 1:8 scale
- Biome names on hover, in the caves too, and a search for the nearest one
- Waypoints, and places logged from screenshots
- Updates by itself while someone plays, and works on phones

## How it works

```
JourneyMap's files ──> server (Rattle) ──> viewer (Rust, WebAssembly, WebGL)
```

The server reads JourneyMap's folder and never changes it. It makes the thumbnails and the biome
index, and tells open maps when a tile changes. The page and the viewer are built into it, so it
ships as a single binary.

Friends can add the land they see with the Fabric mod in [mod/](mod/README.md). It takes a key, and
only land from worlds on the server's list. It never changes JourneyMap's files, and one command
takes it all off the map again.

## Running it

It needs Linux x86-64, Bazel (the version in `.bazelversion`), and a checkout of
[Rattle](https://github.com/anthropics/rattle) with its compiler built, at the path set in
`MODULE.bazel`.

```sh
JM_DATA=/path/to/minecraft/journeymap/data bazel run //:jm_map
```

Then open <http://127.0.0.1:8095>. The other settings are at the top of `src/main.rt`. To try the
viewer without Minecraft or JourneyMap, `bazel run //:mock` serves made-up tiles.

[play/README.md](play/README.md) covers keeping it running, the tunnel, and friends' uploads.

## What's where

| | |
| --- | --- |
| `src/` | the server; the notes at the top of `main.rt` list its routes |
| `viewer/` | the map viewer |
| `web/` | the page and its styles |
| `mod/` | the Fabric mod that sends friends' land |
| `play/` | installing and serving it |
| `tools/` | block colours, the screenshot log, and packing the page into the binary |
| `dev/` | the stand-in server behind `//:mock`, and tests |
| `proofs/` | the tactic Rattle proves the server's checks with |
