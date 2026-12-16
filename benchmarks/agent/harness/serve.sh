#!/usr/bin/env bash
# Builds one runtime from a workspace natively and starts it against a fresh PostgreSQL 18 container.
#
#   serve.sh <workspace> <runtime> <port> <state-dir>
#
# Writes <state-dir>/build.log, <state-dir>/app.log, <state-dir>/app.pid and <state-dir>/pg.name.
# Exit 0 once /ready answers 200, 2 if the build fails, 3 if the app never becomes ready.
set -uo pipefail
WS="$(cd "$1" && pwd)"; RT="$2"; PORT="$3"; STATE="$4"
mkdir -p "$STATE"
# shellcheck disable=SC1091
source "${BENCH_TOOLS:-/opt/bench-tools}/env.sh"

PG_NAME="bench-pg-$PORT"
PG_PORT=$((PORT + 10000))
docker rm -f "$PG_NAME" >/dev/null 2>&1 || true
docker run -d --name "$PG_NAME" -p "127.0.0.1:$PG_PORT:5432" \
  -e POSTGRES_USER=modular_monolith -e POSTGRES_PASSWORD=bench -e POSTGRES_DB=modular_monolith \
  postgres:18-alpine >/dev/null
echo "$PG_NAME" > "$STATE/pg.name"

OUT="$STATE/out"; mkdir -p "$OUT"
build() {
  case "$RT" in
    dotnet) dotnet publish "$WS/src/Api/ModularMonolith.Api.csproj" -c Release -o "$OUT" ;;
    go) (cd "$WS/runtimes/go" && go build -o "$OUT/app" ./cmd/modular-monolith-api) ;;
    rust) (cd "$WS/runtimes/rust" && CARGO_TARGET_DIR="${BENCH_RUST_TARGET:-$STATE/target}" cargo build --release -p modular-monolith-api \
            && cp "${BENCH_RUST_TARGET:-$STATE/target}/release/modular-monolith-api" "$OUT/app") ;;
    typescript) (cd "$WS/runtimes/typescript" && npm ci --no-audit --no-fund && npm run build) ;;
    python) (cd "$WS/runtimes/python" && python3 -m compileall -q modular_monolith) ;;
    java) (cd "$WS/runtimes/java" && mvn -B -q package -Dmaven.test.skip=true) ;;
    *) echo "unknown runtime $RT"; return 1 ;;
  esac
}
build > "$STATE/build.log" 2>&1 || { echo "build failed: $STATE/build.log" >&2; exit 2; }

for _ in $(seq 1 60); do docker exec "$PG_NAME" pg_isready -q -U modular_monolith && break; sleep 1; done

export PORT ASPNETCORE_HTTP_PORTS="$PORT" ASPNETCORE_URLS="http://127.0.0.1:$PORT"
export DATABASE_URL="postgres://modular_monolith:bench@127.0.0.1:$PG_PORT/modular_monolith"
export ConnectionStrings__Database="Host=127.0.0.1;Port=$PG_PORT;Database=modular_monolith;Username=modular_monolith;Password=bench"
export ASPNETCORE_ENVIRONMENT=Development APP_ENV=Development NODE_ENV=development
export Database__ApplyMigrationsOnStartup=true Database__SeedDemoData=true
export Authentication__Mode=LocalJwt Jwt__Issuer=modular-monolith-api Jwt__Audience=modular-monolith-web
export Jwt__SecretKey="agent-benchmark-signing-key-0123456789-0123456789-0123456789-0123456789-abcdef"
export RateLimiting__AuthPermitLimit=10000 EventBus__Transport=InMemory

case "$RT" in
  dotnet) CMD=(dotnet "$OUT/ModularMonolith.Api.dll"); DIR="$OUT" ;;
  go|rust) CMD=("$OUT/app"); DIR="$OUT" ;;
  typescript) CMD=(node dist/api/main.js); DIR="$WS/runtimes/typescript" ;;
  python) CMD=(python3 -m modular_monolith.api.server); DIR="$WS/runtimes/python" ;;
  java) JAR=$(ls "$WS"/runtimes/java/target/*.jar | grep -v original | head -1)
        CMD=(java --enable-native-access=ALL-UNNAMED -jar "$JAR"); DIR="$WS/runtimes/java" ;;
esac
(cd "$DIR" && exec "${CMD[@]}") > "$STATE/app.log" 2>&1 &
echo $! > "$STATE/app.pid"

for _ in $(seq 1 180); do
  if curl -fsS --noproxy '*' "http://127.0.0.1:$PORT/ready" >/dev/null 2>&1; then exit 0; fi
  kill -0 "$(cat "$STATE/app.pid")" 2>/dev/null || break
  sleep 1
done
echo "app not ready: $STATE/app.log" >&2
exit 3
