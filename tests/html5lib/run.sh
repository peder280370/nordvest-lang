#!/bin/bash
# std.html against the tree-construction tests of html5lib (MIT licence): every case must give the tree the tests state.
# Not part of the build or of CI. Run it after changing stdlib/std/html.nv, stdlib/std/xml.nv (the Node and its writer)
# or Scanner in stdlib/std/string.nv and nv_std.c. It needs git, python3, and the network the first time: the tests are
# fetched into the per-user cache, at the last commit that had them (they have since moved to the Web Platform Tests).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../.." && pwd)"
commit=9329e64694e7835d0dcff9811e22856ef6ad16f9
cache="${XDG_CACHE_HOME:-$HOME/Library/Caches}/nordvest/html5lib-tests"
[ -d "$HOME/Library/Caches" ] || cache="${XDG_CACHE_HOME:-$HOME/.cache}/nordvest/html5lib-tests"
if [ ! -d "$cache/tree-construction" ]; then
    mkdir -p "$cache"
    git -C "$cache" init -q
    git -C "$cache" fetch -q --depth 1 https://github.com/html5lib/html5lib-tests.git "$commit"
    git -C "$cache" checkout -q FETCH_HEAD -- tree-construction
fi
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
"$root/nv" build "$here/trees.nv" --release -o "$work/trees" > /dev/null
python3 -I "$here/run.py" "$cache/tree-construction" "$work/cases" "$work/trees" "${1:-5}"
