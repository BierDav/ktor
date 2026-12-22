#!/usr/bin/env bash
# Runs the tests that build.sh built; output also goes to artifacts/logs/smoke-<name>.log and the job summary.
set -uo pipefail
CLR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
cd "$CLR"
mkdir -p artifacts/logs
status=0
for t in tests/*/; do
  name="$(basename "$t")"
  [ -f "$t/$name.ktproj" ] || continue
  echo "== $name"
  timeout 600 dotnet run --no-build --project "$t/$name.ktproj" --configuration Release 2>&1 | tee "artifacts/logs/smoke-$name.log"
  rc=${PIPESTATUS[0]}
  [ "$rc" -eq 0 ] || status=1
  if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
    {
      echo "## Smoke: $name (exit $rc)"
      echo '```'
      grep -E 'PASS|FAIL|ALL PASSED|Unhandled|Exception|: error ' "artifacts/logs/smoke-$name.log" \
        | sed -E "s#$CLR/##g; s/ \[[^]]*\.ktproj\]$//" | sort -u | head -60
      echo '```'
    } >> "$GITHUB_STEP_SUMMARY"
  fi
done
exit $status
