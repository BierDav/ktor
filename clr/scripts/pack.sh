#!/usr/bin/env bash
# Packs every project that built; extra arguments go to dotnet pack.
set -uo pipefail
CLR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
cd "$CLR"
status=0
for project in KotlinxIoBytestring KotlinxIo KtorIo KtorClientDotnet KtorUtils KtorHttp KtorEvents KtorHttpCio KtorWebsockets KtorSerialization KtorWebsocketSerialization KtorSse KtorClientCore KtorClientContentNegotiation KtorClientAuth KtorClientLogging KtorClientDotnetEngine; do
  dotnet pack "$CLR/src/$project/$project.ktproj" --configuration Release "$@" || status=1
done
exit $status
