#!/usr/bin/env bash
# Runs every example. Each must exit 0; one with an .expected file beside it must
# also print exactly that. (Examples whose output depends on the clock, the
# machine or chance have no .expected file.)
# Usage: examples/run.sh            (needs ./gradlew :tools:fatJar first)
#        examples/run.sh --record   write .expected for the examples that print the same twice
set -u
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NV="$DIR/../nv"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
cd "$WORK" || exit 1          # keep .nv-cache out of the repository

sources=("$DIR"/*.nv "$DIR"/*/main.nv)
count=${#sources[@]}
pass=0; total=0
for src in "${sources[@]}"; do
    name="${src#"$DIR"/}"
    expected="${src%.nv}.expected"
    total=$((total + 1))
    at="$(printf '[%*d/%d]' ${#count} $total $count)"   # progress: [ 12/102]
    actual="$(perl -e 'alarm 60; exec @ARGV' "$NV" run "$src" 2>/dev/null </dev/null)"
    rc=$?
    if [ "${1:-}" == "--record" ] && [ $rc -eq 0 ]; then
        again="$(perl -e 'alarm 60; exec @ARGV' "$NV" run "$src" 2>/dev/null </dev/null)"
        if [ "$actual" == "$again" ]; then printf '%s\n' "$actual" > "$expected"; else rm -f "$expected"; fi
    fi
    if [ $rc -ne 0 ]; then
        echo "$at FAIL   $name"                    # did not compile, or crashed
    elif [ -f "$expected" ] && [ "$actual" != "$(cat "$expected")" ]; then
        echo "$at WRONG  $name"                    # ran, but printed something else
    else
        echo "$at ok     $name"; pass=$((pass + 1))
    fi
done
echo
echo "$pass of $total pass"
[ "$pass" -eq "$total" ]
