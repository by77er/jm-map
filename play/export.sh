#!/bin/bash
# Packs the map's own folder (DATA_DIR) for moving it to another machine: friends, keys, sign-ins,
# what they sent, waypoints, tiles and faces. Nothing of JourneyMap's is in it.
#
#   export.sh OUT.tar.gz     writes the archive, and OUT.tar.gz.sha256 with a SHA-256 of every file
#
# The map must be stopped first, so nothing changes while it is packed: disable the scheduled task
# (Disable-ScheduledTask -TaskName 'jm-map (Realm map)'), then stop.sh. While it is stopped, uploads
# fail and the mod keeps them and tries again later, so none are lost. On the other machine, unpack
# it as DATA_DIR and check it with `sha256sum -c --quiet MANIFEST` from inside that folder.
set -euo pipefail
out=${1:?"Usage: export.sh OUT.tar.gz"}
state=$HOME/.config/jm-map
[ -f "$state/env" ] && . "$state/env"
data=${DATA_DIR:-$HOME/.local/share/jm-map}
export XDG_RUNTIME_DIR=${XDG_RUNTIME_DIR:-/run/user/$(id -u)}
if systemctl --user is-active --quiet "${UNIT:-jm-map}" || pgrep -f "^$HOME/.local/bin/jm-map\$" > /dev/null; then
    echo "The map is still running: disable the scheduled task and run stop.sh first." >&2
    exit 1
fi
cd "$data"
trap 'rm -f MANIFEST' EXIT
find . -type f ! -path ./MANIFEST -print0 | sort -z | xargs -0 sha256sum > "$out.sha256"
cp "$out.sha256" MANIFEST
tar -czf "$out" .
echo "$(wc -l < "$out.sha256") files from $data in $out ($(du -h "$out" | cut -f1))"
