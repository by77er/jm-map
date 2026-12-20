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
