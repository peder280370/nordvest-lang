#!/bin/bash
# std.unicode against the test files of the Unicode Character Database: every line of NormalizationTest.txt in the
# four forms and every line of GraphemeBreakTest.txt. Not part of the build or of CI. Run it after changing
# nv_unicode.c, and with --tables to write nv_unicode_tables.h anew, which is how a new version of the standard
# comes in: change `version` here, run with --tables, rebuild the JAR, run again, and run UnicodeRuntimeTest,
# which holds the tables to those of the JDK. It needs curl and python3, and the network the first time: the
# files are fetched into the per-user cache.
set -euo pipefail
version=16.0.0
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../.." && pwd)"
cache="${XDG_CACHE_HOME:-$HOME/Library/Caches}/nordvest/ucd-$version"
[ -d "$HOME/Library/Caches" ] || cache="${XDG_CACHE_HOME:-$HOME/.cache}/nordvest/ucd-$version"
mkdir -p "$cache"
for file in UnicodeData.txt CompositionExclusions.txt CaseFolding.txt DerivedCoreProperties.txt NormalizationTest.txt \
            auxiliary/GraphemeBreakProperty.txt auxiliary/GraphemeBreakTest.txt emoji/emoji-data.txt; do
    [ -s "$cache/$(basename "$file")" ] || curl -sSf -o "$cache/$(basename "$file")" "https://www.unicode.org/Public/$version/ucd/$file"
done
if [ "${1:-}" = "--tables" ]; then
    python3 -I "$here/tables.py" "$cache" "$root/compiler/src/main/resources/nv/runtime/nv_unicode_tables.h"
    echo "rebuild the JAR (./gradlew :tools:fatJar) and run this again without --tables"
    exit 0
fi
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
"$root/nv" build "$here/check.nv" --release -o "$work/check" > /dev/null
"$work/check" "$cache"
