# jm-map

A live web map of a Minecraft server or Realm, drawn from what its players see. It runs at
[map.bitcru.sh](https://map.bitcru.sh).

- Overworld and End by day, by night, as a topographic map and by biome
- Caves and the Nether in slices of 16 blocks of height
- One dimension laid over the other, at the Nether's 1:8 scale
- Biome names on hover, in the caves too, and a search for the nearest one
- Places logged from screenshots, and waypoints that friends set on the page
- Where players are, by name and face, moving smoothly
- Updates by itself while someone plays, and works on phones

## How it works

```
the mod in each player's game ──> server (Rattle) ──> viewer (Rust, WebAssembly, WebGL)
```

The map starts empty and fills in as players explore. Each of them has the Fabric mod in
[mod/](mod/README.md), which sends the land they see. That takes a key, and only land of servers and
Realms on the map's list is taken. The mod can also share where its player is, skip land the
server already has, and open a link that signs its player in on the page, to change waypoints.
Looking at the map needs no sign-in.

The server draws the tiles, makes the thumbnails and the biome index, and tells open maps when a tile
changes. The page and the viewer are built into it, so it ships as a single binary.

## Running it

It needs Linux x86-64, Bazel (the version in `.bazelversion`), and a checkout of
[Rattle](https://github.com/anthropics/rattle) with its compiler built, at the path set in
`MODULE.bazel`.

```sh
bazel run //:jm_map
```

Then open <http://127.0.0.1:8095>. The other settings are at the top of `src/main.rt`. To try the
viewer without Minecraft, `bazel run //:mock` serves made-up tiles.

[play/README.md](play/README.md) covers keeping it running, the tunnel, and friends' uploads.

## What's where

| | |
| --- | --- |
| `src/` | the server; the notes at the top of `main.rt` list its routes |
| `viewer/` | the map viewer |
| `web/` | the page and its styles |
| `mod/` | the Fabric mod that sends what players see |
| `play/` | installing and serving it |
| `tools/` | block colours, the screenshot log, and packing the page into the binary |
| `dev/` | the stand-in server behind `//:mock`, and tests |
| `proofs/` | the tactic Rattle proves the server's checks with |
