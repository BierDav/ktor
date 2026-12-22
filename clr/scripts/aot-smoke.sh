#!/usr/bin/env bash
# aot-smoke.sh <directory with a built Kotlin test> <main class> <AotRoots.csproj> [assembly to keep whole+...] [AotRoots argument...]
# Publishes the test with NativeAOT for linux-x64 and runs it. AotRoots is samples/kotlin-hello/AotRoots of
# BierDav/dotktx.compose.tizen, branch clr/aot. Needs the .NET 10 and 11 SDKs.
set -euo pipefail
dir=$(realpath "$1") main=$2 tool=$(realpath "$3") keep=${4:-}
shift $(($# < 4 ? $# : 4))
cd "$(dirname "$0")/.."
out=$PWD/artifacts/aot/$main
mkdir -p "$out" patched-feed   # NuGet.config names patched-feed, which has nothing that this needs
dotnet run --project "$tool" -- "$dir" "$out/roots.rd.xml" "$@" | tail -3
dotnet publish tests/aot/aot-host.csproj -c Release -r linux-x64 -o "$out" -p:KotlinDir="$dir" -p:KotlinMain="$main" \
  -p:KotlinRoots="$out/roots.rd.xml" -p:KotlinRootAssemblies="$keep" >"$out/publish.log" 2>&1 \
  || { grep -E 'error|Exception' "$out/publish.log" | sort -u | head -40; exit 1; }
grep -oE 'warning IL[0-9]+' "$out/publish.log" | sort | uniq -c || true
grep -E 'will always throw' "$out/publish.log" | sort -u | head -20 || true
ls -la "$out/aot-host"
timeout 300 "$out/aot-host"
