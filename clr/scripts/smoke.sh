#!/usr/bin/env bash
# Runs the smoke tests that exist so far.
set -euo pipefail
CLR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
cd "$CLR"
for t in tests/*/; do
  name="$(basename "$t")"
  [ -f "$t/$name.ktproj" ] || continue
  echo "== $name"
  dotnet run --project "$t/$name.ktproj" --configuration Release
done
