#!/bin/bash
# Checks the packing tool: the same jar every time, and a clear message for each kind of mistake.
set -euo pipefail
pack=$1 classes=$2 built=$3 manifest=$4 mixins=$5
cd "${TEST_SRCDIR}/_main"
fail() { echo "FAILED: $*" >&2; exit 1; }

# run NAME MANIFEST [OPTION VALUE]...
run() {
  local out="$TEST_TMPDIR/$1.jar"
  printf '%s\n' --out "$out" --version 1.2.3 --manifest "$2" --jar "$classes" "${@:3}" > "$TEST_TMPDIR/args"
  "$pack" "$TEST_TMPDIR/args" 2> "$TEST_TMPDIR/said"
}

# refused SAYING NAME MANIFEST [OPTION VALUE]...
refused() {
  if run "${@:2}"; then fail "$2 was packed"; fi
  grep -qF -- "$1" "$TEST_TMPDIR/said" || fail "$2 said: $(cat "$TEST_TMPDIR/said")"
}

edited() { sed "$1" "$manifest" > "$TEST_TMPDIR/$2.json"; echo "$TEST_TMPDIR/$2.json"; }

run once "$manifest" --resource "tiny.mixins.json=$mixins"
sleep 2.1 # zip times are in steps of two seconds
run twice "$manifest" --resource "tiny.mixins.json=$mixins"
cmp "$TEST_TMPDIR/once.jar" "$TEST_TMPDIR/twice.jar" || fail "two runs differ"
cmp "$TEST_TMPDIR/once.jar" "$built" || fail "differs from the built jar"

refused "names tiny.Gone as a \"client\" entry point" entry "$(edited 's/tiny\.Tiny"/tiny.Gone"/' entry)" --resource "tiny.mixins.json=$mixins"
refused "names tiny.mixins.json as a mixin config" no-config "$manifest"
sed 's/TinyMixin/GoneMixin/' "$mixins" > "$TEST_TMPDIR/gone.json"
refused "names tiny.mixin.GoneMixin as a mixin" mixin "$manifest" --resource "tiny.mixins.json=$TEST_TMPDIR/gone.json"
refused "so that the version is set in one place" version "$(edited 's/\${version}/9/' version)" --resource "tiny.mixins.json=$mixins"
refused "isn't valid JSON" json "$(edited 's/"id":/id::/' json)" --resource "tiny.mixins.json=$mixins"
refused "has no fabric.mod.json" nested "$manifest" --resource "tiny.mixins.json=$mixins" --nested "$classes"
run nested "$manifest" --resource "tiny.mixins.json=$mixins" --nested "$built" || fail "a nested mod was refused"
grep -q "META-INF/jars/tiny-1.2.3.jar" "$TEST_TMPDIR/nested.jar" || fail "the nested mod isn't in the jar"
echo ok
