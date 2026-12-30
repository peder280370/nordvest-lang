#!/usr/bin/env bash
# Runs every example. Each must exit 0; one with an .expected file beside it must
# also print exactly that. (Examples whose output depends on the clock, the
# machine or chance have no .expected file.) Each runs with an environment of
# PATH, HOME and TMPDIR only, so that one that reads environment variables
# (app_config.nv) prints the same for everyone.
# Several run at a time, as many as the machine has cores (NV_JOBS=n says another number);
# the lines are printed in the order of the examples, each as soon as those before it are done.
# Usage: examples/run.sh            (needs ./gradlew :tools:fatJar first)
#        examples/run.sh --record   write .expected for the examples that print the same twice
set -u
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NV="$DIR/../nv"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
cd "$WORK" || exit 1          # keep .nv-cache out of the repository
JOBS="${NV_JOBS:-$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)}"
RECORD="${1:-}"
mkdir "$WORK/done"

run() { env -i PATH="$PATH" HOME="$HOME" TMPDIR="${TMPDIR:-/tmp}" perl -e '$p = fork; if (!$p) { setpgrp(0, 0); exec @ARGV; exit 127 } $SIG{ALRM} = sub { kill "KILL", -$p }; alarm 60; waitpid $p, 0; exit($? & 127 ? 124 : $? >> 8)' "$NV" run "$1" 2>/dev/null </dev/null; }

# One example: what became of it is a file named by its number, put in place when it is whole.
one() {  # number, source
    local name expected actual rc again word
    name="${2#"$DIR"/}"
    expected="${2%.nv}.expected"
    actual="$(run "$2")"
    rc=$?
    if [ "$RECORD" == "--record" ] && [ $rc -eq 0 ]; then
        again="$(run "$2")"
        if [ "$actual" == "$again" ]; then printf '%s\n' "$actual" > "$expected"; else rm -f "$expected"; fi
    fi
    if [ $rc -ne 0 ]; then word="FAIL  "                   # did not compile, or crashed
    elif [ -f "$expected" ] && [ "$actual" != "$(cat "$expected")" ]; then word="WRONG "   # ran, but printed something else
    else word="ok    "; fi
    echo "$word $name" > "$WORK/done/$1.part" && mv "$WORK/done/$1.part" "$WORK/done/$1"
}
export -f one run
export NV DIR WORK RECORD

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
