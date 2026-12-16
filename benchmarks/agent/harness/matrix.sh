#!/usr/bin/env bash
# Runs (or resumes) the benchmark matrix: tasks x runtimes x {on,off} x repetitions.
#
#   matrix.sh [--tasks a,b] [--runtimes go,rust] [--conditions on,off] [--reps 1] [--commit <sha>] [--jobs 2]
#
# Every cell gets a fresh workspace, one headless agent run and a score. Finished cells are skipped, so the
# script can be re-run after an interruption. Results land in benchmarks/agent/results/runs/<cell>.json.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../../.." && pwd)"
TASKS="stock-by-category,discontinue-guard,customer-returns"
RUNTIMES="dotnet,go,rust,typescript,python,java"
CONDITIONS="on,off"
REPS=1
JOBS=2
COMMIT="$(git -C "$REPO" rev-parse origin/main)"
WORK="${BENCH_WORK:-/home/user/bench}"
while [[ $# -gt 0 ]]; do
  case "$1" in
    --tasks) TASKS="$2"; shift 2 ;;
    --runtimes) RUNTIMES="$2"; shift 2 ;;
    --conditions) CONDITIONS="$2"; shift 2 ;;
    --reps) REPS="$2"; shift 2 ;;
    --commit) COMMIT="$2"; shift 2 ;;
    --jobs) JOBS="$2"; shift 2 ;;
    *) echo "unknown $1" >&2; exit 1 ;;
  esac
done
OUT="$HERE/../results/runs"; mkdir -p "$OUT" "$WORK/ws" "$WORK/runs"

cells=()
for rep in $(seq 1 "$REPS"); do
  for t in ${TASKS//,/ }; do for r in ${RUNTIMES//,/ }; do for c in ${CONDITIONS//,/ }; do
    cells+=("$t|$r|$c|$rep")
  done; done; done
done

run_cell() {
  IFS='|' read -r t r c rep <<< "$1"
  local id="$t--$r--$c--$rep"
  [ -f "$OUT/$id.json" ] && { echo "skip $id"; return; }
  local ws="$WORK/ws/$id" run="$WORK/runs/$id"
  rm -rf "$ws" "$run"; mkdir -p "$run"
  bash "$HERE/prepare.sh" "$COMMIT" "$c" "$ws" > /dev/null
  echo "agent $id"
  bash "$HERE/run-agent.sh" "$ws" "$t" "$r" "$run" || true
  echo "score $id"
  # Scoring builds and runs apps on fixed ports, so it is serialised with a lock.
  flock "$WORK/score.lock" python3 "$HERE/score.py" --workspace "$ws" --runtime "$r" --condition "$c" --task "$t" \
    --commit "$COMMIT" --out "$run/score.json" || true
  python3 - "$run" "$OUT/$id.json" "$id" "$BENCH_MODEL_LABEL" <<'PY'
import json, sys, pathlib
run, out, cell, model = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2]), sys.argv[3], sys.argv[4]
agent = json.loads((run / "agent.json").read_text()) if (run / "agent.json").exists() else {}
score = json.loads((run / "score.json").read_text()) if (run / "score.json").exists() else {}
out.write_text(json.dumps({"cell": cell, "model": model, "agent": agent, "score": score}, indent=2))
PY
}
export -f run_cell
export HERE OUT WORK COMMIT
export BENCH_MODEL_LABEL="${BENCH_MODEL:-claude-sonnet-5-5}"
printf '%s\n' "${cells[@]}" | xargs -P "$JOBS" -I{} bash -c 'run_cell "$@"' _ {}
python3 "$HERE/report.py" "$OUT" > "$HERE/../results/summary.md"
echo "done: $HERE/../results/summary.md"
