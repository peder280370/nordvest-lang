#!/usr/bin/env bash
# Checks the proofs: everything in cases/ must build, and every file in unproved/ must fail with
# the text in its .expected file. Skips when Lean is not installed.
set -u
cd "$(dirname "$0")"

if ! command -v lake >/dev/null 2>&1; then
    echo "SKIP tests/proofs: lake (Lean) is not on PATH"
    exit 0
fi

failed=0

if lake build 2>&1 | tee /dev/stderr | grep -q "^error"; then
    echo "FAIL cases/: lake build reported errors"
    failed=1
elif [ "${PIPESTATUS[0]}" -ne 0 ]; then
    echo "FAIL cases/: lake build failed"
    failed=1
else
    echo "ok   cases/ ($(ls cases/*.lean | wc -l | tr -d ' ') files)"
fi

for f in unproved/*.lean; do
    out=$(lake env lean -Dexperimental.intrinsic=true -Dexperimental.vcgen=true "$f" 2>&1)
    status=$?
    ok=1
    [ "$status" -ne 0 ] || ok=0
    while IFS= read -r line; do
        [ -z "$line" ] && continue
        printf '%s' "$out" | grep -qF -- "$line" || ok=0
    done < "${f%.lean}.expected"
    if [ "$ok" -eq 1 ]; then
        echo "ok   $f (fails as expected)"
    else
        echo "FAIL $f: expected a failure containing the lines of ${f%.lean}.expected"
        printf '%s\n' "$out"
        failed=1
    fi
done

exit $failed
