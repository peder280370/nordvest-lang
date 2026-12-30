#!/usr/bin/env bash
# Runs every example. Each must exit 0; one with an .expected file beside it must
# also print exactly that. (Examples whose output depends on the clock, the
# machine or chance have no .expected file.) Each runs with an environment of
# PATH, HOME and TMPDIR only, so that one that reads environment variables
# (app_config.nv) prints the same for everyone.
# Usage: examples/run.sh            (needs ./gradlew :tools:fatJar first)
#        examples/run.sh --record   write .expected for the examples that print the same twice
set -u
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NV="$DIR/../nv"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
cd "$WORK" || exit 1          # keep .nv-cache out of the repository

run() { env -i PATH="$PATH" HOME="$HOME" TMPDIR="${TMPDIR:-/tmp}" perl -e '$p = fork; if (!$p) { setpgrp(0, 0); exec @ARGV; exit 127 } $SIG{ALRM} = sub { kill "KILL", -$p }; alarm 60; waitpid $p, 0; exit($? & 127 ? 124 : $? >> 8)' "$NV" run "$1" 2>/dev/null </dev/null; }

sources=("$DIR"/*.nv)
count=${#sources[@]}
pass=0; total=0
for src in "${sources[@]}"; do
    name="${src#"$DIR"/}"
    expected="${src%.nv}.expected"
    total=$((total + 1))
    at="$(printf '[%*d/%d]' ${#count} $total $count)"   # progress: [ 12/102]
    actual="$(run "$src")"
    rc=$?
    if [ "${1:-}" == "--record" ] && [ $rc -eq 0 ]; then
        again="$(run "$src")"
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
