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
jm-map uploads accept-world                     # once a mod with that key has joined the Realm
jm-map uploads on                               # and that player joins again
```

`accept-world` ties the map to the world that the first mod reported, so land from another world is
refused. Accept it only when that was a mod on this Realm.

| Command | |
| --- | --- |
| `jm-map friends list` | who can upload, and how much they have sent |
| `jm-map friends remove NAME` | their key stops working at once; what they sent stays |
| `jm-map friends remove NAME --erase` | and what they sent goes too |
| `jm-map uploads status` / `on` / `off` | off refuses all uploads; what was sent stays on the map |

None of these needs a restart. Everything is in `~/.local/share/jm-map/uploads`, or `UPLOADS_DIR`;
nothing in it is served. The drawn tiles are in the cache folder's `drawn`, and are made again if
deleted. `tools/colors.py` makes the blocks' colours from the mod's export of the game's textures.
