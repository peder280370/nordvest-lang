#!/bin/sh
# Signs the files of a published release and adds the signatures to it.
#
#     tools/sign-release.sh v0.1.0 [key file]
#
# CI builds and publishes the archives; the key is on the maintainer's machine and nowhere else.
# This fetches what CI published, checks each file against SHA256SUMS, signs each (Ed25519, as
# `nv pkg sign`), and uploads `<file>.sig`. Needs the GitHub CLI, signed in, and a built ./nv.
set -eu
TAG="${1:?usage: tools/sign-release.sh <tag> [key file]}"
KEY="${2:-${NV_RELEASE_KEY:-$HOME/.config/nordvest/release.key}}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
[ -f "$KEY" ] || { echo "sign-release: no key at $KEY (nv pkg key <file> makes one)" >&2; exit 1; }
DIR="$(mktemp -d)"
trap 'rm -rf "$DIR"' EXIT
cd "$DIR"
gh release download "$TAG" --repo "$(cd "$ROOT" && gh repo view --json nameWithOwner -q .nameWithOwner)"
rm -f ./*.sig
shasum -a 256 -c SHA256SUMS
"$ROOT/nv" pkg sign ./* --key "$KEY"
gh release upload "$TAG" ./*.sig --clobber --repo "$(cd "$ROOT" && gh repo view --json nameWithOwner -q .nameWithOwner)"
echo "sign-release: $TAG is signed"
