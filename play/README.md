# Serving the map while playing

`install.sh` builds the server and installs it at `~/.local/bin/jm-map`. Run it again after changes.

Prism runs the other two around the game (Edit instance → Settings → Custom commands):

| Prism setting | Command |
| --- | --- |
| Pre-launch command | `powershell -NoProfile -WindowStyle Hidden -Command "Start-Process wsl.exe -WindowStyle Hidden -ArgumentList '-d','Debian','-e','bash','-l','/home/bit/Code/jm-map/play/start.sh'"` |
| Post-exit command | `wsl.exe -d Debian -e bash -l /home/bit/Code/jm-map/play/stop.sh` |

`start.sh` keeps the hidden `wsl.exe` open while it serves, since WSL stops the distribution
once nothing is attached. Logs go to `~/.config/jm-map/` (`play.log`, `server.log`,
`cloudflared.log`).
