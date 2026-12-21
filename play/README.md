# Serving the map

`install.sh` builds the server and installs it at `~/.local/bin/jm-map`. Run it again after
changes, then restart the server (`stop.sh`; the runner brings it back within seconds).

## Always on (current setup)

A Windows scheduled task, **jm-map (Realm map)**, starts at sign-in and runs `always-on.sh` in a
headless `wsl.exe` (no window):

```
conhost.exe --headless wsl.exe -d Debian -e bash -l /home/bit/Code/jm-map/play/always-on.sh
```

`always-on.sh` runs `start.sh` (the server and the tunnel together) and runs it again 5 seconds
after it stops. The map is up whenever the computer is on and signed in.

Turn it off with `Disable-ScheduledTask -TaskName 'jm-map (Realm map)'` and `stop.sh`.

## Only while playing (the alternative)

Disable the scheduled task, and have Prism run the scripts around the game
(Edit instance → Settings → Custom commands):

| Prism setting | Command |
| --- | --- |
| Pre-launch command | `powershell -NoProfile -WindowStyle Hidden -Command "Start-Process wsl.exe -WindowStyle Hidden -ArgumentList '-d Debian -e bash -l /home/bit/Code/jm-map/play/start.sh'"` |
| Post-exit command | `wsl.exe -d Debian -e bash -l /home/bit/Code/jm-map/play/stop.sh` |

Either way, `start.sh` keeps its `wsl.exe` open while it serves, since WSL stops the
distribution once nothing is attached. Logs go to `~/.config/jm-map/` (`play.log`,
`server.log`, `cloudflared.log`).

## Letting friends add to the map

Friends with the Fabric mod can send the land they see. The server draws it into the same views,
under whatever JourneyMap has drawn more recently. The map shows no names. Uploads are off until
they are turned on. The first time:

```
jm-map uploads map mp/The~Hood~of~Sunnyvale     # the folder in JourneyMap's data they add to
jm-map friends add NAME                         # prints where the key is; send that file's text privately
jm-map uploads on
jm-map worlds add CODE The Hood of Sunnyvale    # the Realm's code, which the mod can copy
```

Land from any world whose code isn't on the list is refused, so nobody's single-player world ends up
on the map. Each world's land is kept apart. The map shows the first one added; `jm-map worlds show`
changes that. The code stands for the Realm and its world slot, not for the terrain: if that slot gets
a new world, the code stays the same, so run
`jm-map worlds fresh NAME` then.

| Command | |
| --- | --- |
| `jm-map friends list` | who can upload, and how much they have sent |
| `jm-map friends remove NAME` | their key stops working at once; what they sent stays |
| `jm-map friends remove NAME --erase` | and what they sent goes too |
| `jm-map worlds list` / `rename NAME NEW` / `on NAME` / `off NAME` | the worlds that land may come from |
| `jm-map worlds remove NAME` | refuse a world from now on; what was sent of it stays |
| `jm-map worlds erase NAME` | and what was sent of it is deleted too |
| `jm-map worlds fresh NAME` | take what was sent of it off the map, into `archive` in the folder below |
| `jm-map uploads status` / `on` | |
| `jm-map uploads off` | refuses all uploads and takes what was sent off the map, so it shows only JourneyMap's tiles; `on` brings it back |
| `jm-map uploads pause` | refuses all uploads, but what was sent stays on the map |

None of these needs a restart. To put land from `archive` back, move its `kept` folder back into
`land/CODE` and run `jm-map uploads on`.

The server writes only to its own folder, `~/.local/share/jm-map` (or `DATA_DIR`):

| Folder | |
| --- | --- |
| `uploads` | friends' keys and what they sent; nothing in it is served. Back this one up |
| `drawn`, `drawn-thumbs` | tiles with friends' land in them, and their thumbnails |
| `thumbs`, `biomes` | thumbnails of JourneyMap's own tiles, and the biome index |

All but `uploads` is made again if deleted. JourneyMap's folder is only ever read: the server won't
start if either folder is inside the other, only `src/store.rt` may write (`dev/only_store_writes.sh`
checks that), and `start.sh` mounts JourneyMap's folder read-only for it.

A region is drawn again once nothing new has come for it for 3 seconds, or after 15 seconds if it
keeps coming (`DRAW_QUIET` and `DRAW_LONGEST`, in milliseconds). An upload that was being merged when
the server stopped is tried again by itself; if the server crashes at that too, it is moved to
`land/CODE/aside` and left alone.

`tools/colors.py` makes the blocks' colours from the mod's export of the game's textures. `tools/measured.txt` has the ones that JourneyMap shows differently, measured on a test world.
