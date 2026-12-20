#!/bin/bash
# Ends what start.sh started: the map server and this map's tunnel. Other tunnels are left alone.
pkill -f "^$HOME/.local/bin/jm-map\$"
pkill -f "cloudflared tunnel --no-autoupdate run --token-file $HOME/.config/jm-map/tunnel-token"
exit 0
