#!/usr/bin/env bash
# Builds every CLR project and test in one MSBuild session, so independent projects build in parallel, then checks
# the compiler's input for code that DotKt miscompiles silently. Extra arguments go to dotnet build.
# Log: artifacts/logs/build.log, error summary: artifacts/logs/summary.md (also in the GitHub job summary).
set -uo pipefail
CLR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
"$CLR/scripts/fetch-deps.sh" || exit 1
"$CLR/scripts/gen-files-tests.py" || exit 1
cd "$CLR"
mkdir -p artifacts/logs
status=0
dotnet build Build.proj -t:RestoreAll -p:Configuration=Release "$@" || exit 1
dotnet build Build.proj --no-restore -p:Configuration=Release -p:DotKtBirFormat=json "$@" 2>&1 | tee artifacts/logs/build.log || status=1
python3 scripts/find-dotkt-bugs.py artifacts/obj 2>&1 | sed "s#$(dirname "$CLR")/##" | tee artifacts/logs/dotkt-bugs.log || status=1
{
  echo "## CLR build"
  echo '```'
  grep -E ': error |bir2cir: bir2cir|bir2cir: [a-z ]*: |ilemit: ' artifacts/logs/build.log | grep -v MSB3073 \
    | sed -E 's#'"$(dirname "$CLR")"'/##g; s/ \[[^]]*\.ktproj\]$//' | sort -u | head -80
  cat artifacts/logs/dotkt-bugs.log
  echo '```'
} | tee artifacts/logs/summary.md
[ -n "${GITHUB_STEP_SUMMARY:-}" ] && cat artifacts/logs/summary.md >> "$GITHUB_STEP_SUMMARY"
exit $status
