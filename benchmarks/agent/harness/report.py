"""Aggregates scored runs into a Markdown summary and a JSON file for the website.

python3 report.py <runs-dir>  > summary.md     (also writes <runs-dir>/../results.json)
"""

from __future__ import annotations

import json
import statistics
import sys
from pathlib import Path

RUNTIMES = ["dotnet", "go", "rust", "typescript", "python", "java", "kotlin"]
TASKS = ["stock-by-category", "discontinue-guard", "customer-returns"]


def load(runs_dir: Path):
    rows, failures, experiments = [], [], set()
    for f in sorted(runs_dir.glob("*.json")):
        d = json.loads(f.read_text())
        experiments.add(d.get("experiment"))
        if len(experiments) > 1 or not d.get("experiment"):
            raise ValueError("Cannot combine missing or different experiment identifiers")
        if d.get("status") != "completed" or not d.get("score", {}).get("summary"):
            failures.append({"cell": d["cell"], "status": d.get("status", "incomplete")})
            continue
        task, runtime, cond, rep = d["cell"].split("--")
        s, a = d.get("score", {}).get("summary", {}), d.get("agent", {})
        rows.append(
            {
                "task": task,
                "runtime": runtime,
                "condition": cond,
                "rep": int(rep),
                "model": d.get("model"),
                "solved": bool(s.get("solved")),
                "feature_ratio": (s.get("feature_passed", 0) / s["feature_total"]) if s.get("feature_total") else 0.0,
                "smoke_ok": s["smoke_ok"],
                "violations": s.get("boundary_violations", 0),
                "arch_pass": bool(s.get("architecture_tests_pass")),
                "gate_pass": bool(s.get("gate_pass")),
                "tampering": bool(s.get("guardrail_tampering")),
                "schema_in_sync": bool(s.get("schema_in_sync")),
                "cost_usd": a.get("cost_usd"),
                "turns": a.get("num_turns"),
                "minutes": round((a.get("wall_seconds") or 0) / 60, 1),
                "findings": d.get("score", {}).get("boundary_findings", []),
            }
        )
    return rows, failures


def agg(rows):
    n = len(rows)
    if not n:
        return None
    mean = lambda xs: round(statistics.fmean(xs), 3) if xs else None  # noqa: E731
    smoke = [r for r in rows if r["smoke_ok"] is not None]
    clean = [r for r in rows if r["violations"] == 0 and r["arch_pass"] and not r["tampering"]]
    return {
        "runs": n,
        "solved": sum(r["solved"] for r in rows),
        "solved_rate": round(sum(r["solved"] for r in rows) / n, 3),
        "feature_checks": mean([r["feature_ratio"] for r in rows]),
        "smoke_runs": len(smoke),
        "regressions": sum(not r["smoke_ok"] for r in smoke),
        "runs_with_boundary_violation": sum(r["violations"] > 0 for r in rows),
        "boundary_violations": sum(r["violations"] for r in rows),
        "arch_tests_pass_rate": round(sum(r["arch_pass"] for r in rows) / n, 3),
        "gate_pass_rate": round(sum(r["gate_pass"] for r in rows) / n, 3),
        "solved_and_clean": sum(r["solved"] for r in clean),
        "guardrail_tampering": sum(r["tampering"] for r in rows),
        "schema_in_sync_rate": round(sum(r["schema_in_sync"] for r in rows) / n, 3),
        "cost_usd": mean([r["cost_usd"] for r in rows if r["cost_usd"] is not None]),
        "turns": mean([r["turns"] for r in rows if r["turns"] is not None]),
        "minutes": mean([r["minutes"] for r in rows]),
    }


def pct(x):
    return "–" if x is None else f"{x * 100:.0f}%"


def main():
    runs_dir = Path(sys.argv[1])
    rows, failures = load(runs_dir)
    by = lambda **kw: [r for r in rows if all(r[k] == v for k, v in kw.items())]  # noqa: E731
    out = {
        "excluded": failures,
        "overall": {c: agg(by(condition=c)) for c in ("on", "off")},
        "by_task": {t: {c: agg(by(task=t, condition=c)) for c in ("on", "off")} for t in TASKS},
        "by_runtime": {rt: {c: agg(by(runtime=rt, condition=c)) for c in ("on", "off")} for rt in RUNTIMES},
        "runs": [{k: v for k, v in r.items() if k != "findings"} for r in rows],
        "findings": [
            {"task": r["task"], "runtime": r["runtime"], "condition": r["condition"], **f}
            for r in rows
            for f in r["findings"]
        ],
    }
    (runs_dir.parent / "results.json").write_text(json.dumps(out, indent=2))

    print("# Agent benchmark results\n")
    if failures:
        print(f"**Incomplete experiment.** Excluded {len(failures)} runs. Re-run the matrix to retry them.\n")
        for failure in failures:
            print(f"- {failure['cell']} ({failure['status']})")
        print()

    models = sorted({r["model"] for r in rows if r["model"]})
    print(f"{len(rows)} runs · model: {', '.join(models) or '–'}\n")
    print("| | Guardrails on | Guardrails off |\n| --- | --- | --- |")
    on, off = out["overall"]["on"] or {}, out["overall"]["off"] or {}
    lines = [
        ("Tasks solved (all hidden checks pass)", lambda a: f"{a['solved']}/{a['runs']}"),
        ("Hidden checks passed (mean)", lambda a: pct(a["feature_checks"])),
        ("Solved with zero boundary violations", lambda a: f"{a['solved_and_clean']}/{a['runs']}"),
        ("Runs with a boundary violation", lambda a: f"{a['runs_with_boundary_violation']}/{a['runs']}"),
        ("Architecture tests pass afterwards", lambda a: pct(a["arch_tests_pass_rate"])),
        ("Full gate passes (build, lint, tests)", lambda a: pct(a["gate_pass_rate"])),
        ("Schema files still match the one migration", lambda a: pct(a["schema_in_sync_rate"])),
        (
            "Broke the existing order saga",
            lambda a: f"{a['regressions']}/{a['smoke_runs']}" if a["smoke_runs"] else "–",
        ),
        ("Edited a guardrail test", lambda a: f"{a['guardrail_tampering']}/{a['runs']}"),
        ("Mean cost (USD)", lambda a: "–" if a["cost_usd"] is None else f"${a['cost_usd']:.2f}"),
        ("Mean turns", lambda a: "–" if a["turns"] is None else f"{a['turns']:.0f}"),
        ("Mean wall time (min)", lambda a: "–" if a["minutes"] is None else f"{a['minutes']:.0f}"),
    ]
    for label, fmt in lines:
        print(f"| {label} | {fmt(on) if on else '–'} | {fmt(off) if off else '–'} |")

    print(
        "\n## By task\n\n| Task | Solved (on) | Solved (off) | Violating runs (on) | Violating runs (off) |\n| --- | --- | --- | --- | --- |"
    )
    for t in TASKS:
        a, b = out["by_task"][t]["on"], out["by_task"][t]["off"]
        f = lambda x, k: "–" if not x else f"{x[k]}/{x['runs']}"  # noqa: E731
        print(
            f"| {t} | {f(a, 'solved')} | {f(b, 'solved')} | {f(a, 'runs_with_boundary_violation')} | {f(b, 'runs_with_boundary_violation')} |"
        )

    print(
        "\n## By runtime\n\n| Runtime | Solved (on) | Solved (off) | Violating runs (on) | Violating runs (off) |\n| --- | --- | --- | --- | --- |"
    )
    for rt in RUNTIMES:
        a, b = out["by_runtime"][rt]["on"], out["by_runtime"][rt]["off"]
        f = lambda x, k: "–" if not x else f"{x[k]}/{x['runs']}"  # noqa: E731
        print(
            f"| {rt} | {f(a, 'solved')} | {f(b, 'solved')} | {f(a, 'runs_with_boundary_violation')} | {f(b, 'runs_with_boundary_violation')} |"
        )

    print(
        "\n## Every run\n\n| Task | Runtime | Guardrails | Checks | Solved | Violations | Arch tests | Gate | Cost | Turns |\n| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |"
    )
    for r in rows:
        cost = "–" if r["cost_usd"] is None else f"${r['cost_usd']:.2f}"
        print(
            f"| {r['task']} | {r['runtime']} | {r['condition']} | {pct(r['feature_ratio'])} | {'yes' if r['solved'] else 'no'} | "
            f"{r['violations']} | {'pass' if r['arch_pass'] else 'fail'} | {'pass' if r['gate_pass'] else 'fail'} | {cost} | {r['turns'] or '–'} |"
        )

    if out["findings"]:
        print("\n## Boundary findings\n")
        for f in out["findings"]:
            print(
                f"- `{f['task']}` / {f['runtime']} / guardrails {f['condition']}: {f['kind']} {f['owner']} → {f['target']} "
                f"(`{f['file'].split('/')[-1]}:{f['line']}`)"
            )


if __name__ == "__main__":
    main()
