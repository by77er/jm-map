#!/bin/bash
# Builds the server (with the page and viewer inside it) and installs it where start.sh runs it.
# Installing a copy means a rebuild or `bazel clean` never pulls the binary from under a running game.
set -euo pipefail
cd "$(dirname "$0")/.."
bazel build //:jm_map
mkdir -p "$HOME/.local/bin"
install -m 755 bazel-bin/jm_map "$HOME/.local/bin/jm-map.new"
mv "$HOME/.local/bin/jm-map.new" "$HOME/.local/bin/jm-map"
echo "installed $HOME/.local/bin/jm-map"
