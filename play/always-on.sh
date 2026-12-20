#!/bin/bash
# Keeps the map up for as long as the computer is on: runs start.sh, and runs it again a few
# seconds after it stops (the server or the tunnel died, or the network dropped). A Windows
# scheduled task starts this at sign-in, in a headless wsl.exe that it keeps open.
dir=$(dirname "$0")
while true; do
    "$dir/start.sh"
    sleep 5
done
