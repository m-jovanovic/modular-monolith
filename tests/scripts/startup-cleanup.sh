#!/usr/bin/env bash
# A failed PostgreSQL launch must wait for the slower RabbitMQ launch before removing either container.
set -euo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
unset APP_TEST_DATABASE_URL APP_TEST_RABBITMQ_URL

# Isolate both runners from installed tools and real services.
export PATH="$tmp:$PATH"
printf '#!/usr/bin/env bash\nexit 0\n' > "$tmp/npm"
cat > "$tmp/go" <<'GO'
#!/usr/bin/env bash
if [[ "$*" == "env CGO_ENABLED" ]]; then echo 1; fi
GO
cat > "$tmp/docker" <<'DOCKER'
#!/usr/bin/env bash
set -eu
case "$1 $*" in
  "run "*rabbitmq:*)
    touch "$probe/starting"
    sleep 0.4
    touch "$probe/started"
    ;;
  "run "*postgres:*)
    for _ in {1..200}; do
      if [[ -e "$probe/starting" ]]; then exit 17; fi
      sleep 0.01
    done
    exit 18
    ;;
  "rm "*)
    if [[ ! -e "$probe/started" ]]; then touch "$probe/premature"; fi
    echo "$3" >> "$probe/removed"
    ;;
  *) exit 19 ;;
esac
DOCKER
chmod +x "$tmp/docker" "$tmp/go" "$tmp/npm"

for runtime in go typescript; do
  export probe="$tmp/$runtime-run"
  mkdir "$probe"
  status=0
  bash "$root/runtimes/$runtime/verify.sh" || status=$?
  if [[ "$status" != 17 || -e "$probe/premature" || ! -e "$probe/started" ]] ||
     ! grep -q -- '-rmq-' "$probe/removed" || ! grep -q -- '-pg-' "$probe/removed"; then
    echo "$runtime verification did not await both launches, clean up, and preserve the original failure ($status)" >&2
    exit 1
  fi
done
