#!/usr/bin/env bash
# Builds the CLR projects in dependency order, continuing past failures so CI shows every
# project's errors; extra arguments go to dotnet build. Logs: artifacts/logs/<project>.log,
# error summary: artifacts/logs/summary.md (also appended to the GitHub job summary).
set -uo pipefail
CLR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
"$CLR/scripts/fetch-deps.sh" || exit 1
cd "$CLR"
mkdir -p artifacts/logs
summary=artifacts/logs/summary.md
: > "$summary"
status=0
for project in KotlinxIoBytestring KotlinxIo KtorIo KtorClientDotnet KtorUtils KtorHttp KtorEvents KtorHttpCio KtorWebsockets KtorSerialization KtorWebsocketSerialization KtorSse KtorClientCore KtorClientContentNegotiation KtorClientAuth KtorClientLogging KtorClientDotnetEngine; do
  echo "::group::$project"
  dotnet build "$CLR/src/$project/$project.ktproj" --configuration Release "$@" 2>&1 | tee "artifacts/logs/$project.log"
  rc=${PIPESTATUS[0]}
  echo "::endgroup::"
  if [ "$rc" -eq 0 ]; then
    echo "- ✅ $project" >> "$summary"
  else
    status=1
    echo "::error::$project failed"
    {
      echo "- ❌ $project"
      echo '  ```'
      grep -E ': error ' "artifacts/logs/$project.log" | grep -v 'MSB3073' \
        | sed -E 's/^ +//; s#'"$CLR"'/##g; s#/home/runner/work/ktor/ktor/##g; s/ \[[^]]*\.ktproj\]$//' \
        | sort -u | head -60 | sed 's/^/  /'
      echo '  ```'
    } >> "$summary"
  fi
done
[ -n "${GITHUB_STEP_SUMMARY:-}" ] && { echo "## CLR build"; cat "$summary"; } >> "$GITHUB_STEP_SUMMARY"
exit $status
