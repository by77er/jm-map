#!/bin/bash
# Stops the map: the server and its tunnel. The scheduled task starts it again within a minute, unless
# it is disabled.
export XDG_RUNTIME_DIR=${XDG_RUNTIME_DIR:-/run/user/$(id -u)}
systemctl --user stop "${UNIT:-jm-map}"
