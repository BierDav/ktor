#!/usr/bin/env bash
# Packs the libraries that build.sh built; pass it the same arguments.
set -euo pipefail
cd "$(dirname -- "${BASH_SOURCE[0]}")/.."
dotnet build Build.proj --no-restore -t:Pack -p:Configuration=Release -p:DotKtBirFormat=json "$@"
ls artifacts/packages
