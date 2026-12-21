#!/bin/bash
# Serves the map while Minecraft runs: the map server, and the Cloudflare tunnel that puts it at
# map.bitcru.sh. Prism's pre-launch command runs this in a hidden wsl.exe, which this keeps open
# (WSL stops a distribution once no wsl.exe is attached); stop.sh, the post-exit command, ends it.
#
# Settings, each overridable from the environment or ~/.config/jm-map/env:
#   JM_DATA      JourneyMap's data folder
#   COORDS_FILE  the screenshot coordinate log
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
"$HOME/.local/bin/jm-map" >> "$state/server.log" 2>&1 &
server=$!
"$HOME/.bitty/bin/cloudflared" tunnel --no-autoupdate run --token-file "$state/tunnel-token" >> "$state/cloudflared.log" 2>&1 &
tunnel=$!
trap 'kill $server $tunnel 2>/dev/null' EXIT TERM INT
# When either stops, stop the other, so a half-working map never stays up.
wait -n $server $tunnel
log "stopped (exit $?)"
