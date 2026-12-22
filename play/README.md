# Serving the map

`install.sh` builds the server and installs it at `~/.local/bin/jm-map`. Run it again after
changes, then restart the server (`stop.sh`; the runner brings it back within seconds).

## Always on (current setup)

A Windows scheduled task, **jm-map (Realm map)**, runs `always-on.sh` in a headless `wsl.exe` (no
window), at sign-in and again every minute if it has ended. `<checkout>` is where this repository is:

```
conhost.exe --headless wsl.exe -d Debian -e bash -l <checkout>/play/always-on.sh
```

`always-on.sh` starts the user service `jm-map`, which runs `start.sh` (the server and the tunnel
together) and starts it again 5 seconds after it stops. It then stays, so that `wsl.exe` stays open:
WSL stops the distribution once nothing is attached. Every hour it also runs `faces.py`.

The service keeps the map apart from everything else started with `wsl.exe`. When WSL runs out of
memory and kills one program there, it ends that whole group; the service is outside it. For a user
service to outlive the `wsl.exe` that started it, this has to have been run once:

```
sudo loginctl enable-linger $USER
```

`stop.sh` stops the service; the task starts it again within a minute. Turn it off for good with
`Disable-ScheduledTask -TaskName 'jm-map (Realm map)'` and then `stop.sh`.

## Only while playing (the alternative)

Disable the scheduled task, and have Prism run the scripts around the game
(Edit instance → Settings → Custom commands):

| Prism setting | Command |
| --- | --- |
| Pre-launch command | `powershell -NoProfile -WindowStyle Hidden -Command "Start-Process wsl.exe -WindowStyle Hidden -ArgumentList '-d Debian -e bash -l <checkout>/play/always-on.sh'"` |
| Post-exit command | `wsl.exe -d Debian -e bash -l <checkout>/play/stop.sh` |

Logs go to `~/.config/jm-map/` (`play.log`, `server.log`, `cloudflared.log`) and to
`journalctl --user -u jm-map`. Settings such as `PORT` and `DATA_DIR` go in
`~/.config/jm-map/env`.

## Who can add to the map

Friends with the Fabric mod send the land they see, and the server draws it. The page never shows
who sent which land.
The first time:

```
jm-map group-code new                            # prints where the code is; give that file's text to everyone
jm-map servers add CODE The Hood of Sunnyvale    # the code of the server or Realm, which the mod can copy
jm-map uploads on
```

Everyone uses the one group code, and the mod says the player's Minecraft name with it. A name seen
this way joins the friends list by itself, with its own land, marker and face; the map only checks
that it looks like a Minecraft name. `jm-map group-code new` again makes a new code, and the old one
stops.

One entry covers the Overworld, the Nether and the End. Land of any server or Realm whose code isn't on
the list is refused, so nobody's single-player game ends up on the map. Each one's land is kept apart. The
map shows the first one added; `jm-map servers show` changes that. The code stands for the server's
address, or the Realm and its slot, and not for its land: if it starts over with new land, the code stays
the same, so run `jm-map servers fresh NAME` then.

| Command | |
| --- | --- |
| `jm-map group-code show` / `off` | where the group code is; `off` stops all uploads until there is a new one |
| `jm-map friends list` | who has uploaded, by Minecraft name, and how much |
| `jm-map friends remove NAME` | they can't upload any more; what they sent stays. Works for a name that hasn't come yet too |
| `jm-map friends remove NAME --erase` | and what they sent goes too |
| `jm-map servers list` / `rename NAME NEW` / `on NAME` / `off NAME` | the servers and Realms that land may come from |
| `jm-map servers remove NAME` | refuse its land from now on; what was sent of it stays |
| `jm-map servers erase NAME` | and what was sent of it is deleted too |
| `jm-map servers fresh NAME` | take what was sent of it off the map, into `archive` in the folder below |
| `jm-map uploads status` / `on` | |
| `jm-map uploads off` | refuses all uploads and empties the map; `on` brings it back |
| `jm-map uploads pause` | refuses all uploads, but the map stays |

### Players and waypoints

A friend whose mod shares their location shows on the map with their name from the friends list and
the face of their Minecraft skin, for as long as they keep sending it: it goes 20 seconds after the
last. `jm-map players list` shows who is where.

Where they went is kept as a location history, a small file a day for each friend in
`land/CODE/history`, and kept for ever, unless `HISTORY_DAYS` in the server's environment
says how many days to keep. Anyone can see it in the History panel. Pick a player, and a
timeline under the map shows when they played: zoomed out a bar a day, nearer each login, with
the time offline squeezed between. Choose any stretch of it with its two handles, across as many
logins as you like. Drag the playhead by its knob, or click anywhere on the timeline to put it
there, in the stretch or not, and the map follows. The map draws the path of that stretch, older
parts fainter, with Nether parts dashed where they would be in the Overworld (and the other way
round). The panel lists its stops and trips: where they stayed, travelled, died, teleported,
changed dimension, left and joined. While the player plays, the timeline grows live (`Live`
follows them). A friend signed in on the page can delete their own, the days chosen or all of it.
Removing a friend with `--erase` deletes theirs too.

So a friend's name on the list should be their Minecraft name. `play/faces.py` fetches the faces
from Mojang into `faces` in the folder below; the map never sends visitors there. `always-on.sh`
runs it every hour, and it fetches a face again after a day; `faces.py missing`, every 30 s, fetches
a face that isn't there yet, as soon as a friend comes. `play/faces.py check NAME` says whether
a name is a Minecraft player's, and `play/faces.py set NAME UUID` fixes whose face it is. A friend's
UUID is looked up once and kept, so their face stays theirs if the name is later someone else's.

Friends add, change and delete waypoints on the page, after signing in with a link that their mod
opens. Anyone can see the waypoints; any friend who is signed in may change any of them. Who did
what is kept in a record that is never served.

| Command | |
| --- | --- |
| `jm-map players list` | where players are, by name, as the running server knows |
| `jm-map waypoints list` | the waypoints of the server on the map |
| `jm-map waypoints log` | who changed which, and how, for undoing mistakes |
| `jm-map waypoints remove ID` | deletes one |

Sign-ins last 30 days. Removing a friend signs them out everywhere.

None of these needs a restart. To put land from `archive` back, move its `kept` folder back into
`land/CODE` and run `jm-map uploads on`.

The server writes only to its own folder, `~/.local/share/jm-map` (or `DATA_DIR`):

| Folder | |
| --- | --- |
| `uploads` | the group code, friends' Minecraft UUIDs, sign-ins, what they sent, and the waypoints; nothing in it is served. Back this one up |
| `drawn`, `thumbs` | the tiles, and their thumbnails |
| `faces` | friends' faces, which `play/faces.py` fetches |
| `biomes` | the biome index |

All but `uploads` is made again if deleted. Only `src/store.rt` may write (`dev/only_store_writes.sh`
checks that).

A region is drawn again once nothing new has come for it for 3 seconds, or after 15 seconds if it
keeps coming (`DRAW_QUIET` and `DRAW_LONGEST`, in milliseconds). An upload that was being merged when
the server stopped is tried again by itself; if the server crashes at that too, it is moved to
`land/CODE/aside` and left alone.

### The MCP server

`https://<the map>/mcp` is an [MCP](https://modelcontextprotocol.io) server (Streamable HTTP, JSON
answers), so an AI agent can use the map. In Claude Code:

```sh
claude mcp add --transport http map https://map.bitcru.sh/mcp
```

It has five tools: `read` (what is known at points, along a line, or over a box, and an overview),
`find` (blocks, biomes, lava or water, and waypoints around a point, in clusters), `render` (a PNG
with a labelled grid and highlights), `people` (who is online, and history: times online, deaths,
portals, stops, visits to an area) and `mark` (waypoints). Reading is public, like the page.
`mark` needs a sign-in: ask the mod for a sign-in link and connect with the part after `#` as a
bearer token (`--header "Authorization: Bearer <secret>"`); it then lasts 30 days, like the page's
session. Only what players saw is there, nothing from the seed; areas are capped at 1024 × 1024
blocks, searches at a 2048-block radius, and pictures at 2048 pixels. `dev/mcp_test.py` tests it.

### Links and compression

The address after `#` is the view and the place in that dimension's own blocks, with the zoom:
`#nether/caves/y32/-39,133,2.00` opens the Nether's caves from Y 32 at x −39, z 133. Older links,
`#x,z,zoom` on the Overworld's surface, still open as before.

The page and the viewer are compressed when built, with gzip and, where the `brotli` tool is
installed (as for releases), brotli too; the server sends whichever the browser takes.

### Tiles through a CDN

Tiles can come to browsers through a CDN while everything else comes straight from the map. Each
tile's address carries its version, a hash of its picture, so the CDN may keep it for good; a tile
drawn again the same keeps its address. Block manifests at `/api/blocks/…` say which tiles there are
in 32 × 32 of them, with their versions; the page asks only for those of what it shows, and the CDN
checks them with the map each time. Three settings in the server's environment turn it on:

| Setting | |
| --- | --- |
| `TILES_HOST` | the host name, such as `tiles.example.com`, that only serves tiles, thumbnails and manifests; anything else there is 404 |
| `TILES_URL` | where the page loads them from, such as `https://tiles.example.com`; unset, from the map itself |
| `TILES_ORIGIN` | the page that may use them, such as `https://map.example.com`; `*` if unset |

If the CDN fails, the page goes on with tiles from the map itself.

If the CDN reaches the tiles host through `jm-map-front` with a certificate of its own (such as
Cloudflare's Origin CA), give the front end that pair too: `FRONT_TILES_NAME` (the tiles host's
name), `FRONT_CERT_TILES` and `FRONT_KEY_TILES`, all three or none. Clients that ask for that name
get it; any other name, and none, get `FRONT_CERT`. Renewed files are taken within a minute, like
the main pair. A pair that doesn't fit, or isn't for that name, stops the front end from starting.

`tools/colors.py` makes the blocks' colours from the mod's export of the game's textures. `tools/measured.txt` has corrections to them, measured on a test world.
