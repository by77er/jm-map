#!/bin/sh
# Release notes: the subject of every commit since the last release of the same kind.
# Usage: notes.sh THIS_TAG TAG_GLOB [PATHSPEC...]   e.g. notes.sh mod-v1.4.7 'mod-v*' mod
set -eu
this=$1; glob=$2; shift 2
prev=$(git describe --tags --abbrev=0 --match "$glob" --exclude "$this" HEAD 2>/dev/null || true)
if [ -n "$prev" ]; then
  echo "## Changes since $prev"
  range="$prev..HEAD"
else
  echo "## Changes"
  range=HEAD
fi
echo
log=$(git log --no-merges --format='- %s (%h)' "$range" -- "$@" | head -n 200)
echo "${log:-- No changes in this part since then.}"
