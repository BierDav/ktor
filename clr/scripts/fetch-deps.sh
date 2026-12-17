#!/usr/bin/env bash
# Fetches upstream sources the CLR build compiles but this repository does not contain.
set -euo pipefail
CLR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
mkdir -p "$CLR/external"
if [ ! -d "$CLR/external/kotlinx-io/core" ]; then
  git clone --quiet --depth 1 --branch 0.9.3 https://github.com/Kotlin/kotlinx-io.git "$CLR/external/kotlinx-io"
  # Workarounds for DotKt compiler limits (see docs/clr-notes.md).
  git -C "$CLR/external/kotlinx-io" apply "$CLR/patches/kotlinx-io-0.9.3.patch"
fi
# kotlinx.serialization for the CLR (workstream kotlinx-serialization).
mkdir -p "$CLR/artifacts/feed"
if ! ls "$CLR/artifacts/feed"/DotKtX.Kotlinx.Serialization.Core.*.nupkg >/dev/null 2>&1; then
  gh release download ci-clr-dotkt -R BierDav/kotlinx.serialization -p '*.nupkg' -D "$CLR/artifacts/feed" --clobber
fi
