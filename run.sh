#!/bin/bash
# Starts the stand-in server from inside its Bazel runfiles: run.sh SERVER INDEX_HTML VIEWER_FILES...
# The page's folder becomes WEB_ROOT and the folder of viewer.js becomes PKG_ROOT.
set -euo pipefail
server=$1
web_root=$(cd "$(dirname "$2")" && pwd)
shift 2
pkg_root=
for f in "$@"; do
    case $f in *.js) pkg_root=$(cd "$(dirname "$f")" && pwd) ;; esac
done
[ -n "$pkg_root" ] || { echo "run.sh: the viewer's .js file is missing" >&2; exit 1; }
export WEB_ROOT=$web_root PKG_ROOT=$pkg_root
exec python3 "$server"
