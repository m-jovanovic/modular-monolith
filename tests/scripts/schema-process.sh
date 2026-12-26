#!/usr/bin/env bash
# The schema tool must drain both pipes, including when the child exits with an error.
set -euo pipefail
repo="$(cd "$(dirname "$0")/../.." && pwd)"
fixture="$(mktemp -d)"
trap 'rm -rf "$fixture"' EXIT
dotnet build "$repo/scripts/SyncRuntimeSchemas.cs" -o "$fixture/bin"
cd "$fixture"
mkdir -p runtimes/dotnet
touch runtimes/dotnet/ModularMonolith.slnx
cat > child <<'SH'
#!/usr/bin/env bash
echo 'before stderr'
head -c 2097152 /dev/zero | tr '\0' x >&2
echo 'after stderr' >&2
exit 1
SH
chmod +x child
ulimit -c 0
status=0
DOTNET_HOST_PATH="$fixture/child" timeout 20 dotnet bin/SyncRuntimeSchemas.dll --check > log 2>&1 || status=$?
if [ "$status" -eq 0 ] || [ "$status" -eq 124 ]; then
  echo "Expected a prompt child process failure, got status $status" >&2
  exit 1
fi
grep -q 'before stderr' log
grep -q 'after stderr' log
