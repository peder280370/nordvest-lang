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
    check "nv pkg licenses" $'app 0.1.0       MIT\nshapes 0.1.0    none stated\nnumbers 0.1.0   none stated' "$("$NV" pkg licenses 2>&1 | head -3)"
    contains "nv pkg licenses, with what the compiler adds" "$("$NV" pkg licenses 2>&1)" "Apache-2.0 OR GPL-2.0-or-later (taken under Apache-2.0), in a program that encrypts"
    contains "nv pkg licenses, with SQLite" "$("$NV" pkg licenses 2>&1 | tail -1)" "Public domain, in a program that opens a database of std.sql.sqlite"
    contains "nv pkg licenses --notices" "$("$NV" pkg licenses --notices 2>&1 | head -17)" "Apache License"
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

    # ── Checkouts in place of releases (nv.local) ────────────────────────────────────────────
    # The program asks for shapes by its tag, and shapes for numbers by its. A checkout of
    # numbers, changed, is put in place of the release by a line of nv.local: for this build
    # only, wherever numbers is asked for, and not when the checkout is missing or with --released.
    cp -R "$DIR/app" "$T/dev" && cd "$T/dev" && rm -rf .nv-cache
    printf 'name = "app"\nversion = "0.1.0"\nentry = "main.nv"\n\n[dependencies]\nshapes = { git = "%s", version = "0.1.0" }\n' "file://$T/shp" > nv.pkg
    "$NV" pkg install >/dev/null 2>&1
    LOCK="$(cat nv.lock)"
    check "nv run, from the releases" "$OUT"$'\n[]' "$("$NV" run 2>&1)"
    cp -R "$T/num" "$T/work" && sed -i.bak 's|x / 2.0|x / 4.0|' "$T/work/src/squares.nv" && rm "$T/work/src/squares.nv.bak"
    WORKED=$'circle 2.0: area 13.0, half square 1.0\n1.0\n[]'
    NOTE="nv: numbers is built from ../work (nv.local), not from the release 0.1.0 that nv.pkg names"
    check "nv pkg local" "nv pkg local: 'numbers' is built from ../work" "$("$NV" pkg local numbers ../work 2>&1)"
    check "nv.local is a line for each" 'numbers = { path = "../work" }' "$(grep -v '^#' nv.local)"
    check "nv run, with a checkout in place of a release" "$NOTE"$'\n'"$WORKED" "$("$NV" run 2>&1)"
    check "nv run --released" "$OUT"$'\n[]' "$("$NV" run --released 2>&1)"
    check "nv pkg list, with a checkout" $'app 0.1.0  .  (program, entry main.nv)\n  shapes 0.1.0  file://'"$T"$'/shp\n  numbers 0.2.0  ../work  (nv.local, in place of the release 0.1.0)' "$("$NV" pkg list 2>&1)"
    contains "nv check --released" "$("$NV" check --released 2>&1)" "no errors"
    check "nv pkg list --released" $'app 0.1.0  .  (program, entry main.nv)\n  shapes 0.1.0  file://'"$T"$'/shp\n  numbers 0.1.0  file://'"$T"'/num' "$("$NV" pkg list --released 2>&1)"
    check "nv pkg local, alone" "numbers  ../work" "$("$NV" pkg local 2>&1)"
    "$NV" build >/dev/null 2>&1
    contains "the program says which checkout it was built from" "$("$NV" pkg list --of ./app 2>&1)" "numbers  0.2.0  ../work"
    rm -f app
    "$NV" pkg install >/dev/null 2>&1
    check "nv pkg install is of what nv.pkg names" "$LOCK" "$(cat nv.lock)"
    mv "$T/work" "$T/away"
    check "a checkout that is not there: nv.pkg decides" "$OUT"$'\n[]' "$("$NV" run 2>&1)"
    check "nv pkg local says which are not there" "numbers  ../work  (not there: nv.pkg decides)" "$("$NV" pkg local 2>&1)"
    mv "$T/away" "$T/work"
    sed -i.bak 's/^version = .*/version = "0.0.9"/' "$T/work/nv.pkg" && rm "$T/work/nv.pkg.bak"
    contains "a checkout older than what is asked for" "$("$NV" check 2>&1)" "nv.local: 'numbers' at ../work is 0.0.9, and 'shapes' asks for 0.1.0 or later"
    sed -i.bak 's/^version = .*/version = "0.2.0"/' "$T/work/nv.pkg" && rm "$T/work/nv.pkg.bak"

    # The checkout comes to depend on a package that its release did not: install fetches that one too.
    mkdir -p "$T/extra/src" && printf 'name = "extra"\nversion = "1.0.0"\n' > "$T/extra/nv.pkg"
    printf '/** One more than `x`. */\npub fn more(x: float) → float\n    → x + 1.0\n' > "$T/extra/src/extra.nv"
    (cd "$T/extra" && git init -q -b main . && commit one && git tag v1.0.0)
    printf 'extra = { git = "%s", version = "1.0.0" }\n' "file://$T/extra" >> "$T/work/nv.pkg"
    printf 'import extra\n\n/** The square of `x`. */\npub pure fn square(x: float) → float\n    → x * x\n\n/** Shared inside numbers only. */\npub(pkg) fn half(x: float) → float\n    → more(x) / 4.0\n' > "$T/work/src/squares.nv"
    contains "what a checkout asks for and the lock does not have" "$("$NV" check 2>&1)" "the dependency 'extra' has not been fetched"
    contains "nv pkg install fetches what a checkout asks for" "$("$NV" pkg install 2>&1)" "extra 1.0.0  file://$T/extra  (fetched)"
    check "nv run, with what the checkout asks for" "$NOTE"$'\ncircle 2.0: area 13.0, half square 1.25\n1.0\n[]' "$("$NV" run 2>&1)"
    check "nv run --released, still the releases" "$OUT"$'\n[]' "$("$NV" run --released 2>&1)"

    check "nv pkg local --remove" "nv pkg local: 'numbers' is built from what nv.pkg names" "$("$NV" pkg local numbers --remove 2>&1)"
    check "the last line gone, the file goes" "" "$(ls nv.local 2>/dev/null)"
    printf 'nubmers = { path = "../work" }\n' > nv.local
    contains "a line of nv.local for no package of the build" "$("$NV" check 2>&1)" "nv.local:1:1: error[package-file]: nv.local: no package of this build is named 'nubmers'; a line of nv.local names a package that 'app' depends on, directly or through another (shapes, numbers)"
    printf 'numbers = "../work"\n' > nv.local
    contains "a line of nv.local that is not one" "$("$NV" check 2>&1)" 'nv.local: a line is a package and the directory of its checkout, `numbers = { path = "../numbers" }`; found `numbers = "../work"`'
    rm nv.local

    cd "$DIR"
    unset NV_CACHE_DIR
    rm -rf "$T"
fi

# ── Compiled packages ───────────────────────────────────────────────────────────────────────
# `kit` exports one of everything; `kitapp` uses all of it. The program built against the
# compiled package (its interface files and its code as LLVM IR) must print what it prints
# built from the source.
if ! command -v clang >/dev/null 2>&1; then
    echo "skip compiled packages: no clang"
else
    contains() {  # name, text, part
        if [[ "$2" == *"$3"* ]]; then echo "ok   $1"; else echo "FAIL $1"; echo "  expected to find: $3"; echo "  in: $2"; failed=1; fi
    }
    T="$(mktemp -d)"; T="$(cd "$T" && pwd -P)"
    cd "$DIR/kitapp"
    FROM_SOURCE="$("$NV" run 2>&1)"
    contains "the program, from source" "$FROM_SOURCE" "Counter requires start ≥ 0"

    cd "$DIR/kit"
    DIST="$("$NV" pkg dist -o "$T/dist" 2>&1)"
    contains "nv pkg dist" "$DIST" $'nv pkg dist: kit 0.3.0 → '"$T"$'/dist/kit-0.3.0  (2 modules, contracts checked)\nnv pkg dist: numbers 0.1.0 → '"$T"$'/dist/numbers-0.1.0  (2 modules, contracts checked)\n  note: 1 public pure function without `ensures result == …`; `nv prove` on a program cannot reason about a call of square'
    contains "nv pkg dist, the zip" "$DIST" "nv pkg dist: $T/dist/kit-0.3.0.zip  (2 packages, sha256 "
    check "a compiled package has no source" "LICENSE code interface nv.pkg" "$(ls "$T/dist/kit-0.3.0" | LC_ALL=C sort | tr '\n' ' ' | sed 's/ $//')"
    contains "its nv.pkg says how it was built" "$(cat "$T/dist/kit-0.3.0/nv.pkg")" $'[compiled]\nabi = "3"'
    contains "its interface has no bodies" "$(cat "$T/dist/kit-0.3.0/interface/kit.nvi")" $'pub fn ratio(n: int, d: int) → int\n    requires d != 0\n    ensures result * d <= n\n    todo()'
    contains "a field that is not public has no name" "$(cat "$T/dist/kit-0.3.0/interface/kit.nvi")" $'    let _p2: int\n    pub var step: int'
    cp "$T/dist/kit-0.3.0/code/any.ll" "$T/first.ll"
    "$NV" pkg dist -o "$T/dist" >/dev/null 2>&1
    passes "the same source gives the same code" cmp "$T/first.ll" "$T/dist/kit-0.3.0/code/any.ll"

    cp -R "$DIR/kitapp" "$T/app" && rm -rf "$T/app/.nv-cache"
    cd "$T/app"
    sed -i.bak 's|path = "../kit"|path = "../dist/kit-0.3.0"|' nv.pkg && rm nv.pkg.bak
    check "the program, against the compiled package" "$FROM_SOURCE" "$("$NV" run 2>&1)"
    passes "nv check, against the compiled package" "$NV" check
    check "nv pkg list, with compiled packages" $'kitapp 0.1.0  .  (program, entry main.nv)\n  kit 0.3.0  ../dist/kit-0.3.0\n  numbers 0.1.0  ../dist/numbers-0.1.0' "$("$NV" pkg list 2>&1)"
    contains "nv pkg licenses, with a compiled package" "$("$NV" pkg licenses 2>&1)" "kit 0.3.0       MIT"
    passes "nv build --release, against the compiled package" "$NV" build --release -o rel
    check "the release build" "$(echo "$FROM_SOURCE" | head -17)" "$(./rel 2>&1 | head -17)"
    check "under a collector that runs at every allocation" "$FROM_SOURCE" "$(NV_GC=stress ./rel 2>&1 | head -17; echo "$FROM_SOURCE" | tail -2)"

    # A proof about the program reasons from the contract in the package's interface.
    if command -v lake >/dev/null 2>&1; then
        contains "nv prove, over a compiled package" "$("$NV" prove src/main.nv 2>&1)" "proved    quad      ensures result == x * 4"
    else
        echo "skip nv prove, over a compiled package: no Lean"
    fi

    # One package compiled and the one it depends on from source.
    rm -rf "$T/dist/numbers-0.1.0" && cp -R "$DIR/numbers" "$T/dist/numbers-0.1.0" && rm -rf "$T/dist/numbers-0.1.0/.nv-cache"
    check "a compiled package over a package from source" "$FROM_SOURCE" "$("$NV" run 2>&1)"

    printf 'import kit\n\nclass Mine(name: str) : Counter\n' > src/mine.nv
    contains "a class of a compiled package is not open to subclasses" "$("$NV" check src/mine.nv 2>&1)" "'Mine' cannot extend 'Counter': a class of a compiled package is not open to subclasses"
    rm src/mine.nv
    sed -i.bak 's/^abi = "3"/abi = "0"/' "$T/dist/kit-0.3.0/nv.pkg"
    contains "a package built for another binary interface is refused" "$("$NV" check 2>&1)" "the compiled package 'kit' was built for the binary interface 0"

    # Built without its checks: the package checks nothing, and the program checks what it asks of the package.
    (cd "$DIR/kit" && "$NV" pkg dist -o "$T/dist" --contracts none >/dev/null 2>&1)
    check "a package without checks: the program checks what it requires" $'ratio requires d ≠ 0 (line 47)\nCounter requires start ≥ 0 (line 95)' "$("$NV" run 2>&1 | tail -2)"
    "$NV" build --release -o rel >/dev/null 2>&1
    check "and a release build of the program checks nothing" $'integer division by zero\nno panic' "$(./rel 2>&1 | tail -2)"

    # With and without its checks in one package: the program's --release takes the code without.
    (cd "$DIR/kit" && "$NV" pkg dist -o "$T/dist" --contracts both >/dev/null 2>&1)
    check "a package with both: two code files" "any.ll any.unchecked.ll" "$(ls "$T/dist/kit-0.3.0/code" | LC_ALL=C sort | tr '\n' ' ' | sed 's/ $//')"
    check "a package with both: an ordinary build is checked by the package" "$FROM_SOURCE" "$("$NV" run 2>&1)"
    "$NV" build --release -o rel >/dev/null 2>&1
    check "a package with both: a release build checks nothing" $'integer division by zero\nno panic' "$(./rel 2>&1 | tail -2)"

    # Code that differs from machine to machine: a file for each, and the program takes its own.
    mkdir -p "$T/plat/src" "$T/user/src"
    printf 'name = "plat"\nversion = "1.2.0"\n' > "$T/plat/nv.pkg"
    printf '@if(platform == "windows")\n    pub fn home() → str\n        → "on windows"\n@else\n    pub fn home() → str\n        → "not on windows"\n' > "$T/plat/src/plat.nv"
    printf 'name = "user"\nversion = "0.1.0"\nentry = "main.nv"\n\n[dependencies]\nplat = { path = "../out/plat-1.2.0" }\n' > "$T/user/nv.pkg"
    printf 'import plat\n\nfn main()\n    println(home())\n' > "$T/user/src/main.nv"
    contains "nv pkg dist, code for each machine" "$(cd "$T/plat" && "$NV" pkg dist -o "$T/out" 2>&1)" "code for 6 machines"
    check "a file for each machine" "linux-arm64.ll linux-x86_64.ll macos-arm64.ll macos-x86_64.ll windows-arm64.ll windows-x86_64.ll" "$(ls "$T/out/plat-1.2.0/code" | LC_ALL=C sort | tr '\n' ' ' | sed 's/ $//')"
    check "the code for another machine is another code" "1 0" "$(grep -c 'on windows' "$T/out/plat-1.2.0/code/windows-x86_64.ll" | tr '\n' ' ')$(grep -c 'not on windows' "$T/out/plat-1.2.0/code/windows-x86_64.ll")"
    check "the program takes the code for its own machine" "not on windows" "$(cd "$T/user" && "$NV" run 2>&1)"
    # Each file is code that a Clang of its machine takes: compiled here for that machine, not linked.
    for pair in macos-arm64:arm64-apple-macosx macos-x86_64:x86_64-apple-macosx linux-arm64:aarch64-unknown-linux-gnu linux-x86_64:x86_64-unknown-linux-gnu windows-arm64:aarch64-pc-windows-msvc windows-x86_64:x86_64-pc-windows-msvc; do
        check "the code for ${pair%%:*} compiles for it" "" "$(clang --target="${pair##*:}" -Wno-override-module -c "$T/out/plat-1.2.0/code/${pair%%:*}.ll" -o "$T/plat.o" 2>&1)"
    done
    rm "$T/out/plat-1.2.0/code/"{macos,linux}-*.ll
    contains "a package with no code for this machine is refused" "$(cd "$T/user" && "$NV" check 2>&1)" "the compiled package 'plat' has code for macos-arm64, macos-x86_64, linux-arm64, linux-x86_64, windows-arm64, windows-x86_64, and this is"

    # With no file, nv prove takes every file of the package.
    check "nv prove, in a package, with no file: each of its two files" "2" "$(cd "$DIR/numbers" && "$NV" prove --emit 2>/dev/null | grep -c '^import Nordvest')"

    # The zip: one file with both packages, signed by the vendor and fetched by its address.
    export NV_CACHE_DIR="$T/cache"
    PUB="$("$NV" pkg key "$T/vendor.key" 2>&1 | sed -n 's/^  key = "\(.*\)"$/\1/p')"
    check "nv pkg key" "44" "${#PUB}"
    (cd "$DIR/kit" && "$NV" pkg dist -o "$T/signed" --sign "$T/vendor.key" >/dev/null 2>&1)
    cp "$T/signed/kit-0.3.0.zip" "$T/first.zip"
    (cd "$DIR/kit" && "$NV" pkg dist -o "$T/signed" --sign "$T/vendor.key" >/dev/null 2>&1)
    passes "the same packages give the same zip" cmp "$T/first.zip" "$T/signed/kit-0.3.0.zip"
    contains "the zip has an index" "$(unzip -p "$T/signed/kit-0.3.0.zip" nv.index 2>&1)" 'kit = { version = "0.3.0", dir = "kit-0.3.0", hash = "sha256:'
    # Any file is signed and checked the same way: a release of nv itself.
    printf 'a file' > "$T/any.txt"
    "$NV" pkg sign "$T/any.txt" --key "$T/vendor.key" >/dev/null 2>&1
    check "nv pkg sign, nv pkg verify" "nv pkg verify: $T/any.txt is signed by that key" "$("$NV" pkg verify "$T/any.txt" --key "$PUB" 2>&1)"
    printf 'x' >> "$T/any.txt"
    contains "nv pkg verify, a changed file" "$("$NV" pkg verify "$T/any.txt" --key "$PUB" 2>&1)" "is NOT signed by that key"
    cp -R "$DIR/kitapp" "$T/zapp" && rm -rf "$T/zapp/.nv-cache"
    cd "$T/zapp"
    printf 'name = "kitapp"\nversion = "0.1.0"\nentry = "main.nv"\n\n[dependencies]\n' > nv.pkg
    contains "nv pkg add --url" "$("$NV" pkg add kit --url "file://$T/signed/kit-0.3.0.zip" --version 0.3.0 --key "$PUB" 2>&1)" "nv pkg install: 2 packages in nv.lock"
    contains "nv.lock has the zip by its hash" "$(cat nv.lock)" "kit = { version = \"0.3.0\", url = \"file://$T/signed/kit-0.3.0.zip\", dir = \"kit-0.3.0\", sha256 = \""
    check "the program, against packages from a zip" "$FROM_SOURCE" "$("$NV" run 2>&1)"
    rm -rf "$T/cache/packages"
    contains "an empty cache says to install" "$("$NV" check 2>&1)" "is not in the cache"
    printf 'x' >> "$T/signed/kit-0.3.0.zip"
    contains "a zip that was changed is not the one in nv.lock" "$("$NV" pkg install 2>&1)" "is no longer the file nv.lock records for 'kit'"
    rm nv.lock
    contains "a zip that was changed is not signed by the key" "$("$NV" pkg install 2>&1)" "the signature of file://$T/signed/kit-0.3.0.zip is not by the key on the line of 'kit'"
    cp "$T/first.zip" "$T/signed/kit-0.3.0.zip" && rm "$T/signed/kit-0.3.0.zip.sig"
    contains "a key on the line and no signature" "$("$NV" pkg install 2>&1)" "'kit' is to be signed (its line has a key), and there is no"
    printf 'name = "kitapp"\nversion = "0.1.0"\nentry = "main.nv"\n\n[dependencies]\nkit = { url = "%s", version = "0.3.0" }\n' "$T/vendor.key" > nv.pkg
    check "a file that is no zip of packages" "nv pkg install: what was fetched is not a zip of packages, as \`nv pkg dist\` writes one: it has no nv.index" "$("$NV" pkg install 2>&1)"
    unset NV_CACHE_DIR

    cd "$DIR"
    rm -rf "$T"
fi

"$NV" clean >/dev/null 2>&1
rm -rf "$DIR"/*/.nv-cache
exit $failed
