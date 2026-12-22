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
jm-map friends add NAME                          # prints where the key is; send that file's text privately
jm-map servers add CODE The Hood of Sunnyvale    # the code of the server or Realm, which the mod can copy
jm-map uploads on
```

One entry covers the Overworld, the Nether and the End. Land of any server or Realm whose code isn't on
the list is refused, so nobody's single-player game ends up on the map. Each one's land is kept apart. The
map shows the first one added; `jm-map servers show` changes that. The code stands for the server's
address, or the Realm and its slot, and not for its land: if it starts over with new land, the code stays
the same, so run `jm-map servers fresh NAME` then.

| Command | |
| --- | --- |
| `jm-map friends list` | who can upload, and how much they have sent |
| `jm-map friends remove NAME` | their key stops working at once; what they sent stays |
| `jm-map friends remove NAME --erase` | and what they sent goes too |
| `jm-map servers list` / `rename NAME NEW` / `on NAME` / `off NAME` | the servers and Realms that land may come from |
| `jm-map servers remove NAME` | refuse its land from now on; what was sent of it stays |
| `jm-map servers erase NAME` | and what was sent of it is deleted too |
| `jm-map servers fresh NAME` | take what was sent of it off the map, into `archive` in the folder below |
| `jm-map uploads status` / `on` | |
| `jm-map uploads off` | refuses all uploads and empties the map; `on` brings it back |
| `jm-map uploads pause` | refuses all uploads, but the map stays |

### One code for everyone

Instead of a key for each friend, the map can have one join code to give everyone. A player types it
into the mod's settings, and the mod trades it for a key of their own, under their Minecraft name.
Mojang vouches for the name, the way it does when a player joins a Minecraft server, so someone with the
code can't take another player's name. Each player then shows, signs in and can be removed like any
friend.

| Command | |
| --- | --- |
| `jm-map join-code new https://map.bitcru.sh` | makes a code for the map at that address, as players' mods reach it, in `uploads/keys/join-code.txt`, which only you can read; the old code stops, keys made with it don't |
| `jm-map join-code show` | whether there is one, where, and who is kept out |
| `jm-map join-code off` | no code; keys made with it keep working |

`jm-map friends remove NAME` also keeps that name out: the code no longer lets them back on.
`jm-map friends add NAME` lets them back. The front end asks Mojang's session server, so joining
needs the front end and a way out to the internet; only the map's own address takes joins.

### Players and waypoints

A friend whose mod shares their location shows on the map with their name from the friends list and
the face of their Minecraft skin, for as long as they keep sending it: it goes 20 seconds after the
last. Nothing of it is written down. `jm-map players list` shows who is where.

So a friend's name on the list should be their Minecraft name. `play/faces.py` fetches the faces
from Mojang into `faces` in the folder below; the map never sends visitors there. `always-on.sh`
runs it every hour, and it fetches a face again after a day. `play/faces.py check NAME` says whether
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
| `uploads` | friends' keys and Minecraft UUIDs, sign-ins, what they sent, and the waypoints; nothing in it is served. Back this one up |
| `drawn`, `thumbs` | the tiles, and their thumbnails |
| `faces` | friends' faces, which `play/faces.py` fetches |
| `biomes` | the biome index |

All but `uploads` is made again if deleted. Only `src/store.rt` may write (`dev/only_store_writes.sh`
checks that).

A region is drawn again once nothing new has come for it for 3 seconds, or after 15 seconds if it
keeps coming (`DRAW_QUIET` and `DRAW_LONGEST`, in milliseconds). An upload that was being merged when
the server stopped is tried again by itself; if the server crashes at that too, it is moved to
`land/CODE/aside` and left alone.

`tools/colors.py` makes the blocks' colours from the mod's export of the game's textures. `tools/measured.txt` has corrections to them, measured on a test world.
