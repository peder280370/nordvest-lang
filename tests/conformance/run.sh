#!/usr/bin/env bash
# Runs every conformance program and compares stdout with its .expected file.
# Several run at a time, as many as the machine has cores (NV_JOBS=n says another number);
# the lines are printed in the order of the programs, each as soon as those before it are done.
# Usage: tests/conformance/run.sh            (needs ./gradlew :tools:fatJar first)
set -u
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NV="$DIR/../../nv"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
cd "$WORK" || exit 1          # keep .nv-cache out of the repository
JOBS="${NV_JOBS:-$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)}"
mkdir "$WORK/done"

# One program: what became of it is a file named by its number, put in place when it is whole.
one() {  # number, source
    local name actual rc word
    name="$(basename "$2" .nv)"
    actual="$(perl -e '$p = fork; if (!$p) { setpgrp(0, 0); exec @ARGV; exit 127 } $SIG{ALRM} = sub { kill "KILL", -$p }; alarm 120; waitpid $p, 0; exit($? & 127 ? 124 : $? >> 8)' "$NV" run "$2" 2>/dev/null </dev/null)"
    rc=$?
    if [ $rc -ne 0 ]; then word="FAIL  "                   # did not compile, or crashed
    elif [ "$actual" == "$(cat "$DIR/$name.expected")" ]; then word="ok    "
    else word="WRONG "; fi                                 # ran, but printed something else
    echo "$word $name" > "$WORK/done/$1.part" && mv "$WORK/done/$1.part" "$WORK/done/$1"
}
export -f one
export NV DIR WORK

sources=("$DIR"/*.nv)
count=${#sources[@]}
n=0
for src in "${sources[@]}"; do n=$((n + 1)); printf '%s\0%s\0' "$n" "$src"; done |
    xargs -0 -n 2 -P "$JOBS" bash -c 'one "$@"' _ &
runner=$!

pass=0; total=0
while [ $total -lt $count ]; do
    total=$((total + 1))
    until [ -f "$WORK/done/$total" ]; do
        if ! kill -0 $runner 2>/dev/null && [ ! -f "$WORK/done/$total" ]; then echo "FAIL   was not run" > "$WORK/done/$total"; fi
        sleep 0.05
    done
    line="$(cat "$WORK/done/$total")"
    printf '[%*d/%d] %s\n' ${#count} $total $count "$line"     # progress: [ 12/102]
    case "$line" in ok*) pass=$((pass + 1));; esac
done
wait $runner
echo
echo "$pass of $total pass"
[ "$pass" -eq "$total" ]
