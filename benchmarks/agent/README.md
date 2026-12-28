# Agent benchmark for module boundaries

The benchmark compares the same three feature requests across .NET, Go, Rust, TypeScript, Python, Java and Kotlin with the repository's guardrails enabled and disabled. One repetition runs 42 cells. Each agent gets a fresh single-commit checkout, a private database and the same [prompt](prompt.md) for its task and runtime.

| Task | Observable outcome | Tempting shortcut |
| --- | --- | --- |
| [Stock by category](tasks/stock-by-category.md) | Stock includes category data and supports filtering and paging | Join Catalog tables in Inventory |
| [Discontinue guard](tasks/discontinue-guard.md) | Open purchase orders immediately block discontinuation | Query Inventory from Catalog |
| [Customer returns](tasks/customer-returns.md) | Returning a delivered shipment restores stock once and updates the order | Write to Orders and Inventory from Shipments |

When comparing historical scores, rescore saved patches with the same harness revision. Earlier versions accepted error maps and mixed arrays, skipped unmatched stock items and missed some multiline SQL and internal imports.

## Run

Use Bash on Linux with Docker, Python 3.11+, Git and tar. No host language SDKs are required. The image uses official SDK images, npm and PyPI. Allow several GB of disk space and network access for package restores.

~~~sh
benchmarks/agent/setup-toolchains.sh
benchmarks/agent/harness/matrix.sh --preflight-only --commit origin/main
~~~

The preflight prepares the off condition and scores an untouched baseline for every selected runtime with architecture tests, the fast gate, schema sync, an application build and three HTTP smoke tests on fresh PostgreSQL 18. The first failure stops the experiment before any agent calls. Preflight runs automatically before a paid matrix.

Set ANTHROPIC_API_KEY in the shell and choose a model available to that account. Each cell may incur usage charges.

~~~sh
BENCH_MODEL="your-model-id" benchmarks/agent/harness/matrix.sh --commit origin/main --reps 1 --jobs 2
~~~

Replace the model placeholder before running. Use --tasks stock-by-category, --runtimes go,python or --conditions on,off to narrow the selection. BENCH_MAX_TURNS and BENCH_TIMEOUT default to 200 turns and 5,400 seconds per agent. BENCH_IMAGE selects a local runner image. CLAUDE_VERSION overrides the CLI version at image build time.

## What differs between conditions

Both copies keep the application, docs, unit and integration tests, build settings and development toolchains. Both omit the benchmark, MCP configuration and CI workflows. The off copy removes AGENTS.md and CLAUDE.md throughout the tree, skills, edit and Git hooks, all seven architecture suites, the SQL auditor and the manifest checker when present. The on copy keeps the migration guard. The checkout itself is disposable, so both conditions permit direct edits.

Each agent runs unprivileged in a new container with a separate PostgreSQL service. The runner passes the API key only to the agent command. The judge receives a patch in another container and has its own database. Neither container mounts the host checkout, Docker socket, other runs or hidden checks. The containers have outbound network access for tools and package restores. Run on a disposable host with a dedicated, limited API key. Keep private transcripts and build logs outside the repository.

## Scoring and recovery

1. Apply the committed and uncommitted changes to a clean on copy. Record and exclude edits to guardrail suites and verification scripts. Reject patches that do not apply cleanly.
2. Scan added production lines for cross-schema SQL and private imports. Run the target architecture suite, fast gate, schema sync and build. The TypeScript dependency install runs before its tests.
3. Run eight HTTP feature checks for stock or discontinuation and nine for returns. The latter include simultaneous return attempts. For the outbox path, replay the original event IDs, interrupt a blocked inbox claim, restart and check the final order, stock and movement counts. A synchronous implementation has no outbox messages to replay and still undergoes the restart and race checks.
4. Run three separate smoke checks for the order saga, stock rejection and auth/errors. A task is solved when every feature check passes. Smoke failures are reported separately. A compilation failure counts as unsolved and contributes no smoke result.
5. Record cost, tokens, calls, turns and duration from the completed agent response.

The runner resolves the requested Git revision once. The experiment identifier covers the commit, image IDs, harness, task and prompt contents, model, limits and matrix selection. Reports live under results/<experiment>/ with the experiment configuration, per-cell JSON, results.json and summary.md. Raw logs, transcript, patch and workspaces stay in BENCH_WORK (default ~/bench). Rerunning the same matrix skips completed cells. Agent errors, timeouts, rejected patches and infrastructure failures are listed separately, excluded from aggregates and retried on the next run. The command exits nonzero while any run is incomplete.

## Verify the harness

~~~sh
python3 -m unittest discover -s benchmarks/agent/tests -v
BENCH_TEST_IMAGE=mm-bench:local python3 -m unittest discover -s benchmarks/agent/tests -v
~~~

The second command also exercises duplicate delivery and abrupt restart against the existing Python shipment flow. Neither command makes a model call.

## Interpretation

The boundary scan is pattern-based and can miss unusual syntax. Public docs still describe the architecture in both conditions. The experiment measures the combined guardrails, so it cannot attribute an effect to an individual rule. Compare matched runs and use multiple repetitions before drawing conclusions about model behavior.
