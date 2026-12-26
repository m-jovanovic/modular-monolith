#!/usr/bin/env bash
# Exercise the real runner and jq aggregation with disposable results and no Docker daemon.
set -euo pipefail

fixture="$(mktemp -d)"
trap 'rm -rf "$fixture"' EXIT
cp "$(dirname "$0")/../../benchmarks/run.sh" "$fixture/run.sh"
export BENCH_LOCK_DIR="$fixture/lock"
mkdir "$fixture/results"
echo original > "$fixture/results/latest.json"

sleep() { command sleep 0.01; }
curl() { echo null; }
docker() {
  case "$*" in
    "image inspect "*) echo 1048576 ;;
    *"/api/system/architecture"*) echo '{"runtime":"test"}' ;;
    *"SELECT json_build_object"*)
      if [ -f "$BENCH_OUT_DIR/await-drain" ]; then
        # The post-load query must not hold up the first backlog sample.
        for _ in {1..100}; do
          [ ! -f "$BENCH_OUT_DIR/await-drain" ] && break
          sleep 0.01
        done
        [ ! -f "$BENCH_OUT_DIR/await-drain" ] || return 1
      fi
      echo '{"xactCommit":1,"statementCalls":1,"statementMs":1,"tupFetched":1,"tupInserted":1,"tupUpdated":1,"tupDeleted":1,"blksRead":1,"blksHit":1}' ;;
    *"PendingStock"*) rm -f "$BENCH_OUT_DIR/await-drain"; echo 0 ;;
    *"seed.js") echo '{}' > "$BENCH_OUT_DIR/seed.json" ;;
    *"PHASE=warmup "*) ;;
    *"workload.js")
      local phase="$*" file sample
      phase="${phase#*PHASE=}"
      phase="${phase%% *}"
      file="$BENCH_OUT_DIR/k6-$phase.json"
      if [[ "$BENCH_RUNTIME" == go && "$SCENARIO" == "missing-$phase" ]]; then return 0; fi
      for sample in "${BENCH_OUT_DIR%/*}"/runs/*/"$BENCH_RUNTIME"/round-*/samples-"$phase".ndjson; do
        printf '{"t":%s,"api":{"cpu":1,"mem":1048576}}\n' 1 2 >> "$sample"
      done
      printf '{"phase":"%s","durationSeconds":1,"requests":2,"iterations":2,"droppedIterations":0,"rps":2,"latencyMs":{"p99":1}}\n' "$phase" > "$file"
      if [ "$SCENARIO" = success ]; then touch "$BENCH_OUT_DIR/await-drain"; fi
      if [ "$phase" = capacity ]; then
        case "$SCENARIO" in
          failed) return 1 ;;
          malformed) echo '{' > "$file" ;;
          incomplete) echo '{"durationSeconds":1,"requests":2}' > "$file" ;;
        esac
      fi ;;
  esac
}
export -f docker curl sleep

run() {
  SCENARIO="$1" bash "$fixture/run.sh" --runtimes "$2" --label "$1-$2" --repeats 1 --no-compile --publish --cooldown 0 "${@:3}"
}

for fault in missing-steady missing-capacity missing-signin failed malformed incomplete; do
  if run "$fault" go; then echo "Accepted $fault" >&2; exit 1; fi
  test ! -e "$fixture"/results/runs/*-"$fault"-go/go/round-1/result.json
  test ! -e "$fixture/results/.scratch/go.json"
  grep -qx original "$fixture/results/latest.json"
done

if run missing-sustained go --sustained; then echo "Accepted a missing probe" >&2; exit 1; fi
test ! -e "$fixture"/results/runs/*-missing-sustained-go/go/round-1/result.json
if run missing-capacity go,rust; then echo "Published a partial run" >&2; exit 1; fi
grep -qx original "$fixture/results/latest.json"
jq -e '.runtimes | length == 1 and .[0].id == "rust"' "$fixture"/results/runs/*-missing-capacity-go,rust/results.json

for runtime in python typescript "go, python"; do
  if BENCH_API_WORKERS=3 run uneven "$runtime" --api-cpus 3 > "$fixture/processes.log" 2>&1; then
    echo "Accepted an uneven worker split for $runtime" >&2
    exit 1
  fi
  grep -q BENCH_API_WORKERS "$fixture/processes.log"
done

run success go
jq -e '.runtimes | length == 1 and .[0].repeats.count == 1 and .[0].capacity.rps == 2' "$fixture/results/latest.json"
