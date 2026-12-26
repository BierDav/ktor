#!/usr/bin/env bash
# Downloads the patched DotKt SDK that global.json names, and tmyt's DotKtX libraries built with it, to patched-feed.
# Temporary, until DotKt releases the fixes: https://github.com/BierDav/dotkt/releases/tag/ci-clr-patched-sdk. Needs gh.
set -euo pipefail
cd "$(dirname "$0")/.."
build=$(sed -n 's/.*"DotKt\.Sdk": *"[^"]*-bierdav\.\([0-9]*\)".*/\1/p' global.json)
[ -n "$build" ] || { echo "global.json does not name a patched build" >&2; exit 2; }
mkdir -p patched-feed; rm -f patched-feed/*.nupkg
gh release download ci-clr-patched-sdk -R BierDav/dotkt -D patched-feed -p "*-bierdav.$build.nupkg"
ls patched-feed
