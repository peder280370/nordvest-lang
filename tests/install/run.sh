#!/usr/bin/env bash
# An installed nv, away from the repository: unpacks the release archive into a temporary folder,
# puts a symbolic link to its launcher on the PATH, and compiles and runs a program from a folder
# that has nothing to do with this checkout. Build the archive first: ./gradlew :tools:release
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$DIR/../.."
VERSION="$(tr -d '[:space:]' < "$ROOT/compiler/src/main/resources/nv/version.txt")"
ARCHIVE="$ROOT/tools/build/distributions/nv-$VERSION.tar.gz"
if [[ ! -f "$ARCHIVE" ]]; then
    echo "missing $ARCHIVE: run ./gradlew :tools:release" >&2
    exit 1
fi

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir "$WORK/opt" "$WORK/bin" "$WORK/project"
tar xzf "$ARCHIVE" -C "$WORK/opt"
ln -s "../opt/nv-$VERSION/nv" "$WORK/bin/nv"      # a relative link, the harder case
export PATH="$WORK/bin:$PATH"

failed=0
check() {  # name, expected, actual
    if [[ "$2" == "$3" ]]; then
        echo "ok   $1"
    else
        echo "FAIL $1"; echo "  expected: $2"; echo "  got:      $3"; failed=1
    fi
}

cd "$WORK/project"
check "nv version" "nv $VERSION" "$(nv version)"

cat > hello.nv <<'NV'
import std.math

fn main()
    let xs = [3, 1, 2].sorted()
    print("hello from {xs} and {sqrt(16.0)}")
NV
check "nv run" "hello from [1, 2, 3] and 4.0" "$(nv run hello.nv)"

nv build hello.nv -o hello
check "nv build" "hello from [1, 2, 3] and 4.0" "$(./hello)"

# Packages that depend on each other by path, with the installed nv.
if NV="$WORK/bin/nv" "$ROOT/tests/packages/run.sh" >"$WORK/packages.log" 2>&1; then
    echo "ok   packages (tests/packages/run.sh)"
else
    echo "FAIL packages (tests/packages/run.sh)"; sed 's/^/  /' "$WORK/packages.log"; failed=1
fi

exit $failed
