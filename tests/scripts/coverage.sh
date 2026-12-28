#!/usr/bin/env bash
set -euo pipefail

fixture="$(mktemp -d)"
trap 'rm -rf "$fixture"' EXIT
dotnet build scripts/CheckDotNetCoverage.cs -o "$fixture/bin"
check() { dotnet "$fixture/bin/CheckDotNetCoverage.dll" "$fixture" "$@"; }

cat > "$fixture/coverage.cobertura.xml" <<'XML'
<coverage><package name="ModularMonolith.Api"><class filename="App.cs"><lines>
  <line number="1" hits="1"/><line number="2" hits="0"/>
</lines></class></package></coverage>
XML
check --min 50
if check --min 50.1; then exit 1; fi
for value in NaN Infinity bad -1 101 ''; do
  status=0
  check --min $value || status=$?
  [[ $status == 2 ]] || { echo "Expected argument error for --min $value" >&2; exit 1; }
done
