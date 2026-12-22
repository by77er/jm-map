#!/bin/bash
# Serves the map: the map server, and the Cloudflare tunnel that puts it at map.bitcru.sh. always-on.sh
# runs this as a service.
#
# Settings, each overridable from the environment or ~/.config/jm-map/env:
#   COORDS_FILE  the screenshot coordinate log, which gives the map its places
#   DATA_DIR     the server's own folder; friends' uploads are in it, so keep it
#   PORT         where the server listens; the tunnel sends map.bitcru.sh here
set -u
state=$HOME/.config/jm-map
[ -f "$state/env" ] && . "$state/env"
export PORT=${PORT:-8095}

# One copy at a time: a second launch leaves the first serving.
exec 9> "$state/run.lock"
flock -n 9 || exit 0

log() { echo "$(date '+%F %T') $*" >> "$state/play.log"; }
log "starting"
# How the server ended last time: after a crash, it is quicker to set aside an upload that it was at.
export AFTER_CRASH=
[ -f "$state/crashed" ] && AFTER_CRASH=yes
rm -f "$state/crashed"
"$HOME/.local/bin/jm-map" >> "$state/server.log" 2>&1 &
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
