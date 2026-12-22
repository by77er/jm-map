#!/bin/bash
# Keeps the map up for as long as the computer is on. A Windows scheduled task runs this at sign-in,
# and again within a minute if it ends, in a headless wsl.exe that stays open: WSL stops the
# distribution once nothing is attached.
#
# The map itself runs as a user service, jm-map, which starts again 5 seconds after it stops. That
# keeps it out of the group of everything started with wsl.exe, which ends as a whole when one program
# in it is killed for lack of memory. For the service to outlive that, `loginctl enable-linger` must
# have been run once.
unit=${UNIT:-jm-map}
export XDG_RUNTIME_DIR=${XDG_RUNTIME_DIR:-/run/user/$(id -u)}
running() { case $(systemctl --user is-active "$unit") in active | activating | reloading) ;; *) return 1 ;; esac; }
running || systemd-run --user --quiet --collect --unit="$unit" --setenv=HOME="$HOME" \
    -p Restart=always -p RestartSec=5 "$(dirname "$(realpath "$0")")/start.sh"
# Friends' faces, from Mojang: each is fetched again after a day, so an hourly look costs little; a
# missing one, as of a friend who just came, is fetched within 30 s.
here=$(dirname "$(realpath "$0")")
n=0
while running; do
    if [ $((n % 120)) = 0 ]; then what=refresh; else what=missing; fi
    python3 "$here/faces.py" $what >> "$HOME/.config/jm-map/play.log" 2>&1
    n=$((n + 1))
    sleep 30
done
