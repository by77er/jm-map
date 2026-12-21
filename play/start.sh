#!/bin/bash
# Serves the map while Minecraft runs: the map server, and the Cloudflare tunnel that puts it at
# map.bitcru.sh. Prism's pre-launch command runs this in a hidden wsl.exe, which this keeps open
# (WSL stops a distribution once no wsl.exe is attached); stop.sh, the post-exit command, ends it.
#
# Settings, each overridable from the environment or ~/.config/jm-map/env:
#   JM_DATA      JourneyMap's data folder
#   COORDS_FILE  the screenshot coordinate log
#   DATA_DIR     the server's own folder; friends' uploads are in it, so keep it
#   PORT         where the server listens; the tunnel sends map.bitcru.sh here
set -u
state=$HOME/.config/jm-map
[ -f "$state/env" ] && . "$state/env"
instance=/mnt/c/Users/bit/AppData/Roaming/PrismLauncher/instances/Fabulously-Optimized-26.4.1-unofficial
export JM_DATA=${JM_DATA:-$instance/minecraft/journeymap/data}
export COORDS_FILE=${COORDS_FILE:-/mnt/c/Users/bit/Claude/minecraft-coordinates.json}
export PORT=${PORT:-8095}

# One copy at a time: a second launch while the game runs leaves the first serving.
exec 9> "$state/run.lock"
flock -n 9 || exit 0

log() { echo "$(date '+%F %T') $*" >> "$state/play.log"; }
log "starting"
# How the server ended last time: after a crash, it is quicker to set aside an upload that it was at.
export AFTER_CRASH=
[ -f "$state/crashed" ] && AFTER_CRASH=yes
rm -f "$state/crashed"
# The server never writes to JourneyMap's folder. To have Linux see to that as well, it runs where that
# folder is mounted read-only: in a mount namespace of its own, and then in a second user namespace,
# from which the mount can't be undone. Each step replaces the last, so $! stays the server.
bin=$HOME/.local/bin/jm-map
if unshare --user --map-root-user --mount bash -c 'mount --bind "$1" "$1" && mount -o remount,bind,ro "$1" && [ -r "$1" ] && [ ! -w "$1" ]' _ "$JM_DATA" 2>> "$state/play.log"; then
    unshare --user --map-root-user --mount bash -c '
        mount --bind "$1" "$1" && mount -o remount,bind,ro "$1" || exit 1
        cd / && exec unshare --user --map-user="$3" --map-group="$4" "$2"' \
        _ "$JM_DATA" "$bin" "$(id -u)" "$(id -g)" >> "$state/server.log" 2>&1 &
else
    log "JourneyMap's folder can't be mounted read-only here, so only the server's own checks guard it"
    "$bin" >> "$state/server.log" 2>&1 &
fi
server=$!
"$HOME/.bitty/bin/cloudflared" tunnel --no-autoupdate run --token-file "$state/tunnel-token" >> "$state/cloudflared.log" 2>&1 &
tunnel=$!
trap 'kill $server $tunnel 2>/dev/null' EXIT TERM INT
# When either stops, stop the other, so a half-working map never stays up.
wait -n -p ended $server $tunnel
code=$?
# Above 128 it is a signal; these three are others stopping it, and the rest are its own doing.
if [ "${ended:-}" = "$server" ] && [ $code -gt 128 ]; then
    case $code in
        130 | 137 | 143) ;;
        *) : > "$state/crashed" ;;
    esac
fi
log "stopped (exit $code)"
