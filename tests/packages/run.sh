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

# ── Packages from git ───────────────────────────────────────────────────────────────────────
# The same three packages, fetched: the two libraries in one repository (a directory and a tag
# for each), then each in a repository of its own with two versions. Everything is local: the
# repositories are made here, and the cache is a directory of this run.
if ! command -v git >/dev/null 2>&1; then
    echo "skip packages from git: no git"
else
    T="$(mktemp -d)"; T="$(cd "$T" && pwd -P)"
    export NV_CACHE_DIR="$T/cache"
    commit() { git add -A >/dev/null && git -c user.name=nv -c user.email=nv@example.com commit -q -m "$1"; }
    contains() {  # name, text, part
        if [[ "$2" == *"$3"* ]]; then echo "ok   $1"; else echo "FAIL $1"; echo "  expected to find: $3"; echo "  in: $2"; failed=1; fi
    }

    mkdir "$T/geo" && cp -R "$DIR/numbers" "$DIR/shapes" "$T/geo/" && rm -rf "$T"/geo/*/.nv-cache
    (cd "$T/geo" && git init -q -b main . && commit one && git tag shapes/v0.1.0 && git tag numbers/v0.1.0)
    GEO="file://$T/geo"

    cp -R "$DIR/app" "$T/app" && cd "$T/app" && rm -rf .nv-cache
    printf 'name = "app"\nversion = "0.1.0"\nlicense = "MIT"\nentry = "main.nv"\n\n[dependencies]\nshapes = { git = "%s", version = "0.1.0", dir = "shapes" }\n' "$GEO" > nv.pkg
    contains "a dependency that was not fetched says so" "$("$NV" check 2>&1)" "the dependency 'shapes' has not been fetched: nv.lock has no line for it; run \`nv pkg install\`"
    check "nv pkg install" $'  numbers 0.1.0  '"$GEO"$' (numbers)\n  shapes 0.1.0  '"$GEO"$' (shapes)  (fetched)\nnv pkg install: 2 packages in nv.lock' "$("$NV" pkg install 2>&1)"
    check "nv run, with a package from git" "$OUT"$'\n[]' "$("$NV" run 2>&1)"
    check "nv pkg list, with packages from git" $'app 0.1.0  .  (program, entry main.nv)\n  shapes 0.1.0  '"$GEO"$' (shapes)\n  numbers 0.1.0  '"$GEO"' (numbers)' "$("$NV" pkg list 2>&1)"
    check "nv pkg licenses" $'app 0.1.0      MIT\nshapes 0.1.0   none stated\nnumbers 0.1.0  none stated' "$("$NV" pkg licenses 2>&1)"
    passes "nv build, with a package from git" "$NV" build
    LISTED="$("$NV" pkg list --of ./app 2>&1)"
    contains "the program lists itself" "$LISTED" "app  0.1.0  (MIT)"
    contains "the program lists what it was built from" "$LISTED" "shapes  0.1.0  $GEO (shapes)"
    rm -f app
    check "a second install fetches nothing" $'  numbers 0.1.0  '"$GEO"$' (numbers)\n  shapes 0.1.0  '"$GEO"$' (shapes)\nnv pkg install: 2 packages in nv.lock' "$("$NV" pkg install 2>&1)"

    # What nv.pkg does not list cannot be imported, though the build holds it.
    printf 'import numbers\n\nfn main()\n    println(half(4.0))\n' > src/other.nv
    contains "a package imports only what its nv.pkg lists" "$("$NV" check src/other.nv 2>&1)" "the package 'app' does not list 'numbers' in its nv.pkg"
    rm src/other.nv

    # The cache can go: nv.lock says what to fetch again, and the files must be the same.
    rm -rf "$T/cache/packages"
    contains "an empty cache says to install" "$("$NV" check 2>&1)" "is not in the cache"
    contains "install fetches what nv.lock names" "$("$NV" pkg install 2>&1)" "shapes 0.1.0  $GEO (shapes)  (fetched)"
    passes "nv check, after fetching again" "$NV" check

    # A tag that is moved is noticed, since nv.lock has the commit.
    (cd "$T/geo" && echo "// changed" >> shapes/src/shapes.nv && commit two && git tag -f shapes/v0.1.0 >/dev/null)
    rm -rf "$T/cache/packages"
    contains "a moved tag is refused" "$("$NV" pkg install 2>&1)" "the tag was moved"

    # Each library in a repository of its own; numbers has two versions, and the build takes the
    # highest that anyone asks for.
    mkdir "$T/num" && cp -R "$DIR/numbers/." "$T/num/" && rm -rf "$T/num/.nv-cache"
    (cd "$T/num" && git init -q -b main . && commit one && git tag v0.1.0 &&
        sed -i.bak 's/^version = .*/version = "0.2.0"/' nv.pkg && rm nv.pkg.bak && commit two && git tag v0.2.0)
    mkdir "$T/shp" && cp -R "$DIR/shapes/." "$T/shp/" && rm -rf "$T/shp/.nv-cache"
    (cd "$T/shp" && sed -i.bak "s|^numbers = .*|numbers = { git = \"file://$T/num\", version = \"0.1.0\" }|" nv.pkg && rm nv.pkg.bak &&
        git init -q -b main . && commit one && git tag v0.1.0)
    cd "$T/app" && rm -f nv.lock
    printf 'name = "app"\nversion = "0.1.0"\nentry = "main.nv"\n\n[dependencies]\n' > nv.pkg
    contains "nv pkg add --git takes the newest tag" "$("$NV" pkg add numbers --git "file://$T/num" 2>&1)" "app now depends on numbers 0.2.0"
    contains "nv pkg add --git, a version" "$("$NV" pkg add shapes --git "file://$T/shp" --version 0.1.0 2>&1)" "nv pkg install: 2 packages in nv.lock"
    contains "the highest version asked for is the one built" "$(cat nv.lock)" 'numbers = { version = "0.2.0"'
    check "nv run, with two repositories" "$OUT"$'\n[]' "$("$NV" run 2>&1)"
    sed -i.bak 's/version = "0.2.0"/version = "0.3.0"/' nv.pkg && rm nv.pkg.bak
    contains "nv.pkg ahead of nv.lock says to install" "$("$NV" check 2>&1)" "nv.lock has 'numbers' 0.2.0, and nv.pkg asks for 0.3.0 or later"
    contains "a version without a tag" "$("$NV" pkg install 2>&1)" "cannot fetch 'numbers' 0.3.0: the tag v0.3.0"

    cd "$DIR"
    unset NV_CACHE_DIR
    rm -rf "$T"
fi

"$NV" clean >/dev/null 2>&1
rm -rf "$DIR"/*/.nv-cache
exit $failed
