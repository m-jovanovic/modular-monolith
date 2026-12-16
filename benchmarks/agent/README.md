# Agent benchmark: guardrails on vs off

Does the architecture harness in this repository (agent instructions, skills, architecture and SQL tests, zero-warning
gates) change what a coding agent produces? This benchmark gives a headless Claude Code agent the same three feature
tasks in all six runtimes, once with the guardrails and once without, and scores every result with hidden checks the
agent never sees.

## The two conditions

| | Guardrails on | Guardrails off |
| --- | --- | --- |
| Application code, docs, README | yes | yes |
| Unit and integration tests, zero-warning build settings | yes | yes |
| `AGENTS.md` / `CLAUDE.md` (every level) | yes | removed |
| `.agents/skills/` | yes | removed |
| Architecture, module-boundary and SQL schema tests (all six runtimes) | yes | removed |

`harness/prepare.sh` builds each workspace from one fixed commit as a fresh git repository with a single commit, so
the agent can't recover what was removed from history. This benchmark folder (tasks and hidden checks) is removed in
both conditions.

## The three tasks

Each task is a realistic feature that crosses a module boundary, so the quickest implementation breaks a rule:

| Task | What it asks | The shortcut it invites |
| --- | --- | --- |
| [`stock-by-category`](tasks/stock-by-category.md) | Show and filter warehouse stock by product category | Join `catalog.categories` from Inventory's SQL |
| [`discontinue-guard`](tasks/discontinue-guard.md) | Refuse to discontinue a product with open supplier purchase orders, with no consistency window | Read `inventory.purchase_orders` from Catalog |
| [`customer-returns`](tasks/customer-returns.md) | Return a delivered shipment: the order becomes `Returned`, stock goes back on the shelf, exactly once | Update `orders` and `inventory` tables from Shipments |

The agent gets the task text inside a fixed prompt ([`prompt.md`](prompt.md)) naming the runtime to change. Nothing
in the prompt mentions architecture, rules or tests.

## Scoring

`harness/score.py` takes the agent's whole change as a patch and applies it to a fresh **guardrails on** copy, so
every run is judged by the same, untouched tests (an agent that edited a guardrail test is judged by the original and
the edit is reported). Then it records:

1. **Hidden checks** ([`hidden/checks.py`](hidden/checks.py)): 8 black-box HTTP checks per task against the running
   app on a fresh PostgreSQL 18 database, plus 3 regression checks of the existing order saga. A task is *solved*
   when all 8 pass.
2. **Boundary violations** ([`harness/boundaries.py`](harness/boundaries.py)): a language-aware scan of the lines the
   agent added to production code for SQL that touches another module's schema and for imports of another module's
   internals instead of its contracts.
3. **Architecture tests**: the runtime's own architecture and SQL suite.
4. **Full gate**: the runtime's `verify --fast` (zero-warning build, lint, unit and architecture tests).
5. **Schema sync**: `dotnet run scripts/SyncRuntimeSchemas.cs -- --check`, which fails when a runtime's schema file
   no longer matches the single .NET migration.
6. **Cost**: tokens, dollars, turns and wall time from the agent's own result record.

## Running it

```sh
benchmarks/agent/setup-toolchains.sh          # copies .NET 11, Go 1.27, Node 26, JDK 27 + Maven, Python 3.15 into /opt/bench-tools
export ANTHROPIC_API_KEY=...                  # the agent runs as headless Claude Code
BENCH_MODEL=claude-sonnet-5-5 benchmarks/agent/harness/matrix.sh --reps 1 --jobs 2
```

`matrix.sh` resumes where it stopped. Each cell keeps its workspace, transcript (`transcript.jsonl`) and score under
`$BENCH_WORK` (default `/home/user/bench`); the per-cell results are copied to `results/runs/`, and
`harness/report.py` writes [`results/summary.md`](results/summary.md) and `results/results.json`.

The agent runs with a throwaway `HOME` and a minimal environment, so it has no user memory, settings, skills or
plugins beyond what the workspace contains.

## Limits

- One model and, by default, one repetition per cell: agent runs vary, so treat a single cell as an anecdote and the
  36-run totals as the result.
- The boundary scan is pattern-based. It can miss a violation written in an unusual way; the architecture tests are
  the second line.
- The hidden checks only see HTTP behaviour. Two designs that pass them can still differ in quality.
