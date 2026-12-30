#!/usr/bin/env bash
# Runs every conformance program and compares stdout with its .expected file.
# Usage: tests/conformance/run.sh            (needs ./gradlew :tools:fatJar first)
set -u
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NV="$DIR/../../nv"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
cd "$WORK" || exit 1          # keep .nv-cache out of the repository

sources=("$DIR"/*.nv)
count=${#sources[@]}
pass=0; total=0
for src in "${sources[@]}"; do
    name="$(basename "$src" .nv)"
    total=$((total + 1))
    at="$(printf '[%*d/%d]' ${#count} $total $count)"   # progress: [ 12/102]
    actual="$(perl -e '$p = fork; if (!$p) { setpgrp(0, 0); exec @ARGV; exit 127 } $SIG{ALRM} = sub { kill "KILL", -$p }; alarm 120; waitpid $p, 0; exit($? & 127 ? 124 : $? >> 8)' "$NV" run "$src" 2>/dev/null </dev/null)"
    rc=$?
    if [ $rc -ne 0 ]; then
        echo "$at FAIL   $name"                    # did not compile, or crashed
    elif [ "$actual" == "$(cat "$DIR/$name.expected")" ]; then
        echo "$at ok     $name"; pass=$((pass + 1))
    else
        echo "$at WRONG  $name"                    # ran, but printed something else
    fi
done
echo
echo "$pass of $total pass"
[ "$pass" -eq "$total" ]
