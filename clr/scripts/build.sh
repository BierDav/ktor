#!/usr/bin/env bash
# Builds the CLR projects in dependency order (continuing past failures so CI shows every
# project's errors); extra arguments go to dotnet build.
set -uo pipefail
CLR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
"$CLR/scripts/fetch-deps.sh" || exit 1
cd "$CLR"
status=0
for project in KotlinxIoBytestring KotlinxIo KtorIo KtorUtils KtorClientDotnet; do
  echo "::group::$project"
  dotnet build "$CLR/src/$project/$project.ktproj" --configuration Release "$@" || { status=1; echo "::error::$project failed"; }
  echo "::endgroup::"
done
exit $status
