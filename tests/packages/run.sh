#!/usr/bin/env bash
# Packages by path: a program, the library it depends on, and the library that one depends on.
# Runs the commands that need no file argument, from the package root and from below it.
# NV names the nv to use; the default is this checkout's.
set -uo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NV="${NV:-$DIR/../../nv}"
failed=0

check() {  # name, expected, actual
    if [[ "$2" == "$3" ]]; then
        echo "ok   $1"
    else
        echo "FAIL $1"; echo "  expected: $2"; echo "  got:      $3"; failed=1
    fi
}
passes() {  # name, command…
    local name="$1"; shift
    if out="$("$@" 2>&1)"; then echo "ok   $name"; else echo "FAIL $name"; echo "$out" | sed 's/^/  /'; failed=1; fi
}

OUT=$'circle 2.0: area 13.0, half square 2.0\n1.0'

cd "$DIR/app"
check "nv run, in a program"            "$OUT"$'\n["a", "b"]'   "$("$NV" run a b 2>&1)"
mkdir -p below
check "nv run, from a directory below"  "$OUT"$'\n["--flag"]'   "$(cd below && "$NV" run -- --flag 2>&1)"
rmdir below
passes "nv build, in a program"         "$NV" build
check "the binary is named after the package" "$OUT"$'\n[]'     "$(./app 2>&1)"
rm -f app
check "nv pkg list" $'app 0.1.0  .  (program, entry main.nv)\n  shapes 0.1.0  ../shapes\n  numbers 0.1.0  ../numbers' "$("$NV" pkg list 2>&1)"
passes "nv check, in a program"         "$NV" check

cd "$DIR/shapes"
passes "nv test, in a library with a dependency" "$NV" test
check "nv run, in a library" "nv run: the package 'shapes' is a library: nv.pkg names no entry file. \`nv test\` runs its tests; \`entry = \"main.nv\"\` makes it a program" "$("$NV" run 2>&1)"

cd "$DIR/numbers"
passes "nv test, in a library"          "$NV" test
passes "nv check, in a library"         "$NV" check

"$NV" clean >/dev/null 2>&1
rm -rf "$DIR"/*/.nv-cache
exit $failed
