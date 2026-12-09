#!/usr/bin/env bash
# Runtime benchmark: boots each runtime against a fresh PostgreSQL 18, seeds the same data set,
# and measures it with the k6 workload in k6/workload.js.
#
# Needs: Docker (with Compose v2), curl and jq. Works on Linux and macOS (bash 3.2).
#
#   benchmarks/run.sh                                  # all six runtimes, default profile
#   benchmarks/run.sh --runtimes rust,go --duration 30s
#   benchmarks/run.sh --api-cpuset 0-1 --db-cpuset 2-3 --k6-cpuset 4-7   # pin cores on a quiet Linux box
#
# Results go to benchmarks/results/runs/<timestamp>-<label>/ (one folder per runtime plus results.json),
# and --publish also copies results.json to benchmarks/results/latest.json, which modularmonolith.com reads.
set -euo pipefail

BENCH_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$BENCH_DIR/.." && pwd)"

RUNTIMES="dotnet,rust,go,java,typescript,python"
RATE=400
VUS=64
DURATION=60s
WARMUP=30s
LABEL="$(hostname -s 2>/dev/null || hostname)"
SKIP_BUILD=0
PUBLISH=0
COOLDOWN=10
WEIGHTS=""
export BENCH_API_CPUS="${BENCH_API_CPUS:-2}"
export BENCH_DB_CPUS="${BENCH_DB_CPUS:-2}"
export BENCH_API_MEMORY="${BENCH_API_MEMORY:-2g}"
export BENCH_DB_MEMORY="${BENCH_DB_MEMORY:-2g}"
export BENCH_API_CPUSET="${BENCH_API_CPUSET:-}"
export BENCH_DB_CPUSET="${BENCH_DB_CPUSET:-}"
export BENCH_K6_CPUSET="${BENCH_K6_CPUSET:-}"
export BENCH_K6_VERSION="${BENCH_K6_VERSION:-2.4.0}"

usage() {
  sed -n '2,13p' "$0" | sed 's/^# \{0,1\}//'
  cat <<EOF

Options:
  --runtimes LIST     comma-separated runtimes (default: $RUNTIMES)
  --rate N            steady phase arrival rate, requests/s (default: $RATE)
  --vus N             capacity phase virtual users (default: $VUS)
  --duration D        length of each measured phase (default: $DURATION)
  --warmup D          unmeasured warm-up before the phases (default: $WARMUP)
  --label NAME        machine label in the results (default: hostname)
  --api-cpus N        CPU quota of the runtime container (default: $BENCH_API_CPUS)
  --db-cpus N         CPU quota of PostgreSQL (default: $BENCH_DB_CPUS)
  --api-cpuset SET    pin the runtime to these cores (Linux), e.g. 0-1
  --db-cpuset SET     pin PostgreSQL to these cores
  --k6-cpuset SET     pin the load generator to these cores
  --skip-build        reuse existing mm-bench/<runtime>:local images
  --weights JSON      override action weights for an experiment, e.g. '{"login":0,"register":0}'
  --publish           copy the run's results.json to benchmarks/results/latest.json
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --runtimes) RUNTIMES="$2"; shift 2 ;;
    --rate) RATE="$2"; shift 2 ;;
    --vus) VUS="$2"; shift 2 ;;
    --duration) DURATION="$2"; shift 2 ;;
    --warmup) WARMUP="$2"; shift 2 ;;
    --label) LABEL="$2"; shift 2 ;;
    --api-cpus) BENCH_API_CPUS="$2"; shift 2 ;;
    --db-cpus) BENCH_DB_CPUS="$2"; shift 2 ;;
    --api-cpuset) BENCH_API_CPUSET="$2"; shift 2 ;;
    --db-cpuset) BENCH_DB_CPUSET="$2"; shift 2 ;;
    --k6-cpuset) BENCH_K6_CPUSET="$2"; shift 2 ;;
    --skip-build) SKIP_BUILD=1; shift ;;
    --publish) PUBLISH=1; shift ;;
    --cooldown) COOLDOWN="$2"; shift 2 ;;
    --weights) WEIGHTS="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown option: $1" >&2; usage; exit 2 ;;
  esac
done

for tool in docker curl jq; do
  command -v "$tool" >/dev/null 2>&1 || { echo "missing required tool: $tool" >&2; exit 1; }
done

STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
RUN_DIR="$BENCH_DIR/results/runs/$STAMP-$LABEL"
SCRATCH="$BENCH_DIR/results/.scratch"
mkdir -p "$RUN_DIR" "$SCRATCH"
export BENCH_OUT_DIR="$SCRATCH"
export BENCH_UID="$(id -u)"

COMPOSE="docker compose --progress quiet -f $BENCH_DIR/compose.yaml"
DOCKER_SOCK="$(docker context inspect --format '{{.Endpoints.docker.Host}}' 2>/dev/null | sed 's#^unix://##')"
[ -S "$DOCKER_SOCK" ] || DOCKER_SOCK=/var/run/docker.sock

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*"; }

now_ms() {
  # macOS date has no %N.
  if date +%s%N 2>/dev/null | grep -qv N; then echo $(( $(date +%s%N) / 1000000 )); else python3 -c 'import time; print(int(time.time()*1000))'; fi
}

psql_q() {
  $COMPOSE exec -T postgres psql -U modular_monolith -d modular_monolith -AtX -v ON_ERROR_STOP=1 -c "$1"
}

# HTTP calls from inside the network (busybox wget in the postgres image), so no host port is published.
api_get() {
  $COMPOSE exec -T postgres wget -qO- "http://api:8080$1"
}

api_post() {
  $COMPOSE exec -T postgres wget -qO- --header 'Content-Type: application/json' --post-data "$2" "http://api:8080$1"
}

container_id() { $COMPOSE ps -q "$1"; }

# One NDJSON line per second: cumulative CPU nanoseconds and working-set memory of the runtime and PostgreSQL.
start_sampler() {
  local out="$1" api_id db_id
  api_id="$(container_id api)"; db_id="$(container_id postgres)"
  (
    while :; do
      t="$(now_ms)"
      a="$(curl -s --unix-socket "$DOCKER_SOCK" "http://localhost/containers/$api_id/stats?stream=false&one-shot=true" || true)"
      d="$(curl -s --unix-socket "$DOCKER_SOCK" "http://localhost/containers/$db_id/stats?stream=false&one-shot=true" || true)"
      jq -nc --argjson t "$t" --argjson a "${a:-null}" --argjson d "${d:-null}" '
        def s: if . == null then null else {cpu: .cpu_stats.cpu_usage.total_usage,
          mem: ((.memory_stats.usage // 0) - (.memory_stats.stats.inactive_file // .memory_stats.stats.total_inactive_file // 0))} end;
        {t: $t, api: ($a | s), db: ($d | s)}' >> "$out" 2>/dev/null || true
      sleep 1
    done
  ) &
  SAMPLER_PID=$!
}

stop_sampler() {
  kill "$SAMPLER_PID" 2>/dev/null || true
  wait "$SAMPLER_PID" 2>/dev/null || true
}

# CPU (average and peak cores) and memory (average and peak MiB) for one container over a sample file.
summarize_samples() {
  jq -s --arg c "$2" '
    map(select(.[$c] != null and .[$c].cpu != null)) as $s
    | if ($s | length) < 2 then null else
      [range(1; $s | length) as $i | (($s[$i][$c].cpu - $s[$i-1][$c].cpu) / 1e6) / ($s[$i].t - $s[$i-1].t)] as $cores
      | {
          cpuCoresAvg: ((($s[-1][$c].cpu - $s[0][$c].cpu) / 1e6) / ($s[-1].t - $s[0].t)),
          cpuCoresPeak: ($cores | max),
          cpuSeconds: (($s[-1][$c].cpu - $s[0][$c].cpu) / 1e9),
          memoryMiBAvg: (($s | map(.[$c].mem) | add) / ($s | length) / 1048576),
          memoryMiBPeak: (($s | map(.[$c].mem) | max) / 1048576)
        } end' "$1"
}

DB_STATS_SQL="SELECT json_build_object(
  'xactCommit', xact_commit, 'xactRollback', xact_rollback,
  'tupReturned', tup_returned, 'tupFetched', tup_fetched, 'tupInserted', tup_inserted,
  'tupUpdated', tup_updated, 'tupDeleted', tup_deleted, 'blksRead', blks_read, 'blksHit', blks_hit,
  'statementCalls', (SELECT coalesce(sum(calls), 0) FROM bench.pg_stat_statements(true) WHERE dbid = d.datid),
  'statementMs', (SELECT coalesce(sum(total_exec_time), 0) FROM bench.pg_stat_statements(true) WHERE dbid = d.datid),
  'connections', (SELECT count(*) FROM pg_stat_activity WHERE datname = d.datname AND backend_type = 'client backend'))
  FROM pg_stat_database d WHERE datname = current_database()"

BACKLOG_SQL="SELECT (SELECT count(*) FROM orders.orders WHERE status = 'PendingStock')
  + (SELECT count(*) FROM users.outbox_messages WHERE processed_on_utc IS NULL AND attempt_count < 10)
  + (SELECT count(*) FROM catalog.outbox_messages WHERE processed_on_utc IS NULL AND attempt_count < 10)
  + (SELECT count(*) FROM inventory.outbox_messages WHERE processed_on_utc IS NULL AND attempt_count < 10)
  + (SELECT count(*) FROM orders.outbox_messages WHERE processed_on_utc IS NULL AND attempt_count < 10)
  + (SELECT count(*) FROM shipments.outbox_messages WHERE processed_on_utc IS NULL AND attempt_count < 10)"

# Seconds until every placed order has left PendingStock and every outbox is empty.
wait_for_drain() {
  local start backlog
  start="$(now_ms)"
  while :; do
    backlog="$(psql_q "$BACKLOG_SQL" 2>/dev/null || echo 1)"
    if [ "$backlog" = "0" ]; then break; fi
    if [ $(( $(now_ms) - start )) -gt 180000 ]; then
      log "  backlog did not drain within 180s ($backlog left)"; echo "null"; return
    fi
    sleep 0.5
  done
  jq -n --argjson ms "$(( $(now_ms) - start ))" '$ms / 1000'
}

run_k6() {
  local script="$1"; shift
  $COMPOSE --profile load run --rm --no-deps "$@" k6 run --quiet "k6/$script"
}

measure_phase() {
  local runtime="$1" phase="$2" out="$3" samples before after drain phase_started
  samples="$out/samples-$phase.ndjson"
  : > "$samples"
  psql_q "SELECT bench.pg_stat_statements_reset()" >/dev/null
  before="$(psql_q "$DB_STATS_SQL")"
  phase_started="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  start_sampler "$samples"
  run_k6 workload.js -e PHASE="$phase" -e RATE="$RATE" -e VUS="$VUS" -e DURATION="$DURATION" -e WEIGHTS="$WEIGHTS"
  stop_sampler
  after="$(psql_q "$DB_STATS_SQL")"
  cp "$SCRATCH/k6-$phase.json" "$out/k6-$phase.json"
  # Keep the runtime's warnings and errors from this phase next to the results, for diagnosing failures.
  # Kept whole (stack traces included) only when it mentions a failure.
  $COMPOSE logs --no-color --no-log-prefix --since "$phase_started" api > "$out/api-$phase.log" 2>&1 || true
  if grep -qiE 'error|fail|exception|panic|timeout|refused' "$out/api-$phase.log"; then
    tail -n 5000 "$out/api-$phase.log" > "$out/api-$phase.log.tmp" && mv "$out/api-$phase.log.tmp" "$out/api-$phase.log"
  else
    rm -f "$out/api-$phase.log"
  fi
  drain="$(wait_for_drain)"
  log "  $phase: async backlog drained in ${drain}s"
  jq -n \
    --slurpfile k6 "$out/k6-$phase.json" \
    --argjson api "$(summarize_samples "$samples" api)" \
    --argjson db "$(summarize_samples "$samples" db)" \
    --argjson before "$before" --argjson after "$after" \
    --argjson drain "$drain" '
    ($k6[0]) as $k
    | ($after | with_entries(.value = (.value - ($before[.key] // 0)))) as $d
    | $k + {
        backlogDrainSeconds: $drain,
        api: $api,
        db: ($db + {
          transactionsPerSecond: ($d.xactCommit / $k.durationSeconds),
          queriesPerSecond: ($after.statementCalls / $k.durationSeconds),
          queriesPerRequest: (if $k.requests > 0 then $after.statementCalls / $k.requests else null end),
          dbTimeMsPerRequest: (if $k.requests > 0 then $after.statementMs / $k.requests else null end),
          rowsReadPerRequest: (if $k.requests > 0 then ($d.tupFetched) / $k.requests else null end),
          rowsWrittenPerRequest: (if $k.requests > 0 then ($d.tupInserted + $d.tupUpdated + $d.tupDeleted) / $k.requests else null end),
          cacheHitRatio: (if ($d.blksHit + $d.blksRead) > 0 then $d.blksHit / ($d.blksHit + $d.blksRead) else null end),
          rollbacks: $d.xactRollback,
          connectionsAtEnd: $after.connections
        }),
        cpuMsPerRequest: (if $k.requests > 0 and $api != null then ($api.cpuSeconds * 1000 / $k.requests) else null end)
      }' > "$out/$phase.json"
}

bench_runtime() {
  local runtime="$1" out="$RUN_DIR/$runtime" t0 ready_ms idle_samples arch image_bytes user_json
  mkdir -p "$out"
  export BENCH_RUNTIME="$runtime"

  if [ "$SKIP_BUILD" -eq 0 ]; then
    log "$runtime: building image"
    docker build -q -f "$REPO_ROOT/runtimes/$runtime/Dockerfile" -t "mm-bench/$runtime:local" "$REPO_ROOT" >/dev/null
  fi
  image_bytes="$(docker image inspect -f '{{.Size}}' "mm-bench/$runtime:local")"

  log "$runtime: starting a fresh PostgreSQL"
  $COMPOSE down -v --remove-orphans >/dev/null 2>&1 || true
  $COMPOSE up -d --wait postgres >/dev/null
  psql_q "CREATE SCHEMA IF NOT EXISTS bench; CREATE EXTENSION IF NOT EXISTS pg_stat_statements SCHEMA bench;" >/dev/null

  log "$runtime: starting the runtime"
  t0="$(now_ms)"
  $COMPOSE up -d --no-deps api >/dev/null
  until api_get /ready >/dev/null 2>&1; do
    if [ $(( $(now_ms) - t0 )) -gt 300000 ]; then
      log "$runtime: not ready after 300s"; $COMPOSE logs --tail 50 api; return 1
    fi
    sleep 0.2
  done
  ready_ms=$(( $(now_ms) - t0 ))
  arch="$(api_get /api/system/architecture)"
  log "$runtime: ready in ${ready_ms}ms ($(echo "$arch" | jq -r .runtime))"

  sleep 5
  idle_samples="$out/samples-idle.ndjson"; : > "$idle_samples"
  start_sampler "$idle_samples"; sleep 5; stop_sampler

  log "$runtime: seeding the data set"
  for user in admin warehouse; do
    api_post /api/users/register "{\"email\":\"$user@bench.local\",\"password\":\"Bench!Password123\",\"firstName\":\"Bench\",\"lastName\":\"$user\"}" >/dev/null
  done
  psql_q "UPDATE users.user_roles SET role_name = 'Admin' WHERE user_id = (SELECT id FROM users.users WHERE email = 'admin@bench.local');
          UPDATE users.user_roles SET role_name = 'WarehouseOperator' WHERE user_id = (SELECT id FROM users.users WHERE email = 'warehouse@bench.local');" >/dev/null
  rm -f "$SCRATCH/seed.json"
  run_k6 seed.js
  [ -s "$SCRATCH/seed.json" ] || { log "$runtime: seeding failed"; return 1; }

  log "$runtime: warm-up ($WARMUP)"
  run_k6 workload.js -e PHASE=warmup -e WARMUP_DURATION="$WARMUP" -e WEIGHTS="$WEIGHTS" >/dev/null
  wait_for_drain >/dev/null

  log "$runtime: steady phase ($RATE req/s for $DURATION)"
  measure_phase "$runtime" steady "$out"
  log "$runtime: capacity phase ($VUS VUs for $DURATION)"
  measure_phase "$runtime" capacity "$out"

  jq -n \
    --arg id "$runtime" --argjson arch "$arch" --argjson readyMs "$ready_ms" --argjson imageBytes "$image_bytes" \
    --argjson idle "$(summarize_samples "$idle_samples" api)" \
    --slurpfile steady "$out/steady.json" --slurpfile capacity "$out/capacity.json" '
    { id: $id, runtime: $arch.runtime, startupMs: $readyMs, imageMiB: ($imageBytes / 1048576),
      idleMemoryMiB: ($idle.memoryMiBAvg // null), steady: $steady[0], capacity: $capacity[0] }' > "$out/result.json"
  rm -f "$out"/samples-*.ndjson "$out"/k6-*.json "$out/steady.json" "$out/capacity.json"
  $COMPOSE down -v --remove-orphans >/dev/null 2>&1 || true
}

host_json() {
  local os cpu cores mem
  os="$(uname -sm)"
  if [ "$(uname -s)" = "Darwin" ]; then
    cpu="$(sysctl -n machdep.cpu.brand_string)"; cores="$(sysctl -n hw.ncpu)"; mem="$(( $(sysctl -n hw.memsize) / 1073741824 ))"
  else
    cpu="$(grep -m1 'model name' /proc/cpuinfo | cut -d: -f2- | sed 's/^ *//')"; cores="$(nproc)"
    mem="$(( $(grep MemTotal /proc/meminfo | awk '{print $2}') / 1048576 ))"
  fi
  jq -n --arg label "$LABEL" --arg os "$os" --arg cpu "$cpu" --argjson cores "$cores" --argjson mem "$mem" \
    --arg docker "$(docker version --format '{{.Server.Version}}')" \
    '{label: $label, os: $os, cpu: $cpu, logicalCores: $cores, memoryGiB: $mem, docker: $docker}'
}

trap 'stop_sampler 2>/dev/null || true; $COMPOSE down -v --remove-orphans >/dev/null 2>&1 || true' EXIT
SAMPLER_PID=""

log "run $STAMP on $LABEL: runtimes=$RUNTIMES rate=$RATE vus=$VUS duration=$DURATION"
docker pull -q postgres:18-alpine >/dev/null
docker pull -q "grafana/k6:$BENCH_K6_VERSION" >/dev/null

COMPLETED=""
for runtime in $(echo "$RUNTIMES" | tr ',' ' '); do
  if bench_runtime "$runtime"; then
    COMPLETED="$COMPLETED $runtime"
  else
    log "$runtime: FAILED, continuing with the next runtime"
    $COMPOSE down -v --remove-orphans >/dev/null 2>&1 || true
  fi
  sleep "$COOLDOWN"
done
rm -f "$SCRATCH/seed.json"

result_files=""
for runtime in $COMPLETED; do result_files="$result_files $RUN_DIR/$runtime/result.json"; done
[ -n "$result_files" ] || { log "no runtime completed"; exit 1; }

# shellcheck disable=SC2086
jq -s \
  --arg stamp "$STAMP" --arg commit "$(git -C "$REPO_ROOT" rev-parse HEAD 2>/dev/null || echo unknown)" \
  --argjson host "$(host_json)" \
  --arg rate "$RATE" --arg vus "$VUS" --arg duration "$DURATION" --arg warmup "$WARMUP" \
  --arg apiCpus "$BENCH_API_CPUS" --arg dbCpus "$BENCH_DB_CPUS" --arg apiMem "$BENCH_API_MEMORY" --arg dbMem "$BENCH_DB_MEMORY" \
  --arg k6 "$BENCH_K6_VERSION" --arg weights "$WEIGHTS" '
  { schemaVersion: 1,
    runAt: ($stamp | strptime("%Y%m%dT%H%M%SZ") | todate),
    commit: $commit,
    host: $host,
    profile: { steadyRate: ($rate | tonumber), capacityVus: ($vus | tonumber), phaseDuration: $duration, warmup: $warmup,
               apiCpus: ($apiCpus | tonumber), dbCpus: ($dbCpus | tonumber), apiMemory: $apiMem, dbMemory: $dbMem,
               k6: $k6, postgres: "18", weightOverrides: (if $weights == "" then null else ($weights | fromjson) end) },
    runtimes: (. | sort_by(-.capacity.rps)) }' $result_files > "$RUN_DIR/results.json"

log "results: $RUN_DIR/results.json"
jq -r '.runtimes[] | [.id, (.capacity.rps|floor), (.steady.latencyMs.p99*100|floor/100), (.steady.api.memoryMiBAvg|floor)] | @tsv' "$RUN_DIR/results.json" \
  | awk 'BEGIN{printf "%-12s %12s %16s %12s\n","runtime","max req/s","p99 @steady ms","memory MiB"} {printf "%-12s %12s %16s %12s\n",$1,$2,$3,$4}'

if [ "$PUBLISH" -eq 1 ]; then
  cp "$RUN_DIR/results.json" "$BENCH_DIR/results/latest.json"
  log "published to benchmarks/results/latest.json"
fi
