#!/usr/bin/env bash
# Downloads the trial packages of upstream main (BierDav/dotkt, release trial-4b9d5b8e0) to patched-feed. Needs gh.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p patched-feed; rm -f patched-feed/*.nupkg
gh release download trial-4b9d5b8e0 -R BierDav/dotkt -D patched-feed -p '*.nupkg'
ls patched-feed
