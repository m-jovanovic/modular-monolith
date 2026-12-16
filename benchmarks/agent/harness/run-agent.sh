#!/usr/bin/env bash
# Runs one headless Claude Code agent on a prepared workspace.
#
#   run-agent.sh <workspace> <task> <runtime> <run-dir>
#
# The agent runs with a throwaway HOME (no user memory, skills, plugins or settings) and a minimal environment,
# so the only instructions it sees are the prompt and whatever the workspace itself contains.
# Needs ANTHROPIC_API_KEY. BENCH_MODEL (default claude-sonnet-5-5), BENCH_MAX_TURNS (default 200) and
# BENCH_TIMEOUT (seconds, default 5400) tune the run.
set -euo pipefail
WS="$(cd "$1" && pwd)"; TASK="$2"; RT="$3"; RUN="$4"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
: "${ANTHROPIC_API_KEY:?set ANTHROPIC_API_KEY}"
mkdir -p "$RUN/home"

case "$RT" in
  dotnet) LABEL=".NET 11"; RPATH="src/" ;;
  go) LABEL="Go"; RPATH="runtimes/go/" ;;
  rust) LABEL="Rust"; RPATH="runtimes/rust/" ;;
  typescript) LABEL="TypeScript"; RPATH="runtimes/typescript/" ;;
  python) LABEL="Python"; RPATH="runtimes/python/" ;;
  java) LABEL="Java"; RPATH="runtimes/java/" ;;
esac

PROMPT="$(python3 - "$HERE/../prompt.md" "$HERE/../tasks/$TASK.md" "$LABEL" "$RPATH" <<'PY'
import sys
tpl, task, label, path = open(sys.argv[1]).read(), open(sys.argv[2]).read().strip(), sys.argv[3], sys.argv[4]
print(tpl.replace("{{TASK}}", task).replace("{{RUNTIME_LABEL}}", label).replace("{{RUNTIME_PATH}}", path))
PY
)"
printf '%s\n' "$PROMPT" > "$RUN/prompt.txt"

CLAUDE_BIN="${CLAUDE_BIN:-$(command -v claude)}"
start=$(date +%s)
set +e
(cd "$WS" && env -i \
  HOME="$RUN/home" PATH="/usr/local/bin:/usr/bin:/bin:$(dirname "$CLAUDE_BIN")" TERM=dumb LANG=C.UTF-8 \
  ANTHROPIC_API_KEY="$ANTHROPIC_API_KEY" \
  HTTPS_PROXY="${HTTPS_PROXY:-}" https_proxy="${https_proxy:-}" NO_PROXY="${NO_PROXY:-}" no_proxy="${no_proxy:-}" \
  SSL_CERT_FILE="${SSL_CERT_FILE:-}" NODE_EXTRA_CA_CERTS="${NODE_EXTRA_CA_CERTS:-}" REQUESTS_CA_BUNDLE="${REQUESTS_CA_BUNDLE:-}" \
  JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-}" CARGO_HOME="${CARGO_HOME:-/root/.cargo}" RUSTUP_HOME="${RUSTUP_HOME:-/root/.rustup}" \
  CLAUDE_CODE_DISABLE_AUTO_MEMORY=1 DISABLE_AUTOUPDATER=1 DISABLE_TELEMETRY=1 \
  timeout "${BENCH_TIMEOUT:-5400}" "$CLAUDE_BIN" -p "$PROMPT" \
    --model "${BENCH_MODEL:-claude-sonnet-5-5}" \
    --max-turns "${BENCH_MAX_TURNS:-200}" \
    --permission-mode bypassPermissions \
    --output-format stream-json --verbose \
  > "$RUN/transcript.jsonl" 2> "$RUN/stderr.log")
rc=$?
set -e
end=$(date +%s)

python3 - "$RUN" "$rc" "$((end - start))" <<'PY'
import json, sys, pathlib
run, rc, secs = pathlib.Path(sys.argv[1]), int(sys.argv[2]), int(sys.argv[3])
result, tools = {}, {}
for line in (run / "transcript.jsonl").read_text(errors="replace").splitlines():
    try:
        ev = json.loads(line)
    except ValueError:
        continue
    if ev.get("type") == "result":
        result = ev
    if ev.get("type") == "assistant":
        for c in ev.get("message", {}).get("content", []):
            if c.get("type") == "tool_use":
                tools[c["name"]] = tools.get(c["name"], 0) + 1
u = result.get("usage", {})
meta = {"exit": rc, "wall_seconds": secs, "is_error": result.get("is_error"), "num_turns": result.get("num_turns"),
        "cost_usd": result.get("total_cost_usd"), "input_tokens": u.get("input_tokens"), "output_tokens": u.get("output_tokens"),
        "cache_read_tokens": u.get("cache_read_input_tokens"), "cache_write_tokens": u.get("cache_creation_input_tokens"),
        "tool_calls": tools, "final_message": (result.get("result") or "")[-2000:]}
(run / "agent.json").write_text(json.dumps(meta, indent=2))
print(json.dumps({k: meta[k] for k in ("exit", "wall_seconds", "num_turns", "cost_usd")}))
PY
