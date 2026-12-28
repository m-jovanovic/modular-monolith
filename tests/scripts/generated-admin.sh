#!/usr/bin/env bash
# Run the generated app against an empty database, without the commerce fixtures.
set -euo pipefail
runtime="$1"
cd "$2"
db="bootstrap_$runtime"
docker exec "$3" createdb -U modular_monolith "$db"

case "$runtime" in
  dotnet) api=(dotnet src/Api/bin/Release/net11.0/ModularMonolith.Api.dll) ;;
  go)
    go build -o ./api ./cmd/modular-monolith-api
    api=(./api) ;;
  rust)
    # Reuse the dependencies already compiled by the generated coverage gate.
    eval "$(cargo llvm-cov show-env --export-prefix)"
    binary="$(cargo build --bin modular-monolith-api --message-format=json-render-diagnostics |
      jq -er 'select(.reason == "compiler-artifact" and .target.name == "modular-monolith-api" and .executable) | .executable')"
    api=("$binary") ;;
  python)
    python -m pip install --quiet .
    api=(python -m modular_monolith.api.server) ;;
  typescript) api=(node dist/api/main.js) ;;
  java) api=(java --enable-native-access=ALL-UNNAMED -jar target/modular-monolith-api-java.jar) ;;
  kotlin)
    gradle --no-daemon assemble
    api=(java --enable-native-access=ALL-UNNAMED -cp 'build/libs/app.jar:build/dependencies/*' io.modularmonolith.api.MainKt) ;;
  *) echo "Unknown runtime $runtime" >&2; exit 1 ;;
esac

export PORT=8080 ASPNETCORE_HTTP_PORTS=8080 ASPNETCORE_ENVIRONMENT=Development
export DATABASE_URL="postgres://modular_monolith:modular_monolith_ci@localhost:5432/$db"
export ConnectionStrings__Database="Host=localhost;Database=$db;Username=modular_monolith;Password=modular_monolith_ci"
export Database__ApplyMigrationsOnStartup=true Database__SeedDemoData=false EventBus__Transport=InMemory
export Jwt__SecretKey="$(openssl rand -hex 64)"
export FirstAdmin__Password='Owner!Passw0rd'
url="http://127.0.0.1:$PORT"
stop() {
  kill "$pid" 2>/dev/null || true
  wait "$pid" || true
}

# On restart a different bootstrap email must not create a second administrator.
for email in owner@example.com another@example.com; do
  FirstAdmin__Email="$email" "${api[@]}" &
  pid=$!
  trap stop EXIT
  for _ in {1..120}; do
    kill -0 "$pid"
    if curl -fs "$url/ready" >/dev/null; then break; fi
    sleep 0.5
  done
  curl -fsS "$url/ready" >/dev/null
  token="$(curl -fsS "$url/api/users/login" --json \
    '{"email":"owner@example.com","password":"Owner!Passw0rd"}' | jq -er '.accessToken')"
  curl -fsS "$url/api/users" -H "Authorization: Bearer $token" |
    jq -e '(.items | length) == 1 and .items[0].email == "owner@example.com" and .items[0].roles == ["Admin"]'
  stop
  trap - EXIT
done
