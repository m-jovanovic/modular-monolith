"""Scores one finished agent run.

    python3 score.py --workspace W --runtime go --condition off --task customer-returns --commit <sha> --out results/x.json

1. Takes the agent's full change (committed or not) as a patch against the workspace's baseline commit.
2. Applies it to a fresh "guardrails on" copy of the template, so every run is judged by the same, untouched
   architecture/SQL tests (an "on" agent that edited those tests is judged by the originals, and the edit is reported).
3. Runs the static boundary scan, the runtime's architecture suite, its full fast gate (zero-warning build, lint,
   unit and architecture tests), then builds and starts the app against PostgreSQL 18 and runs the hidden checks.
"""
from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import boundaries  # noqa: E402

sys.path.insert(0, str(HERE.parent / "hidden"))
import checks as hidden_checks  # noqa: E402

GUARDRAIL_PATHS = [
    "tests/ModularMonolith.ArchitectureTests",
    "runtimes/go/tests/architecture",
    "runtimes/rust/crates/architecture-tests",
    "runtimes/typescript/tests/architecture.test.ts",
    "runtimes/python/tests/test_architecture.py",
    "runtimes/java/src/test/java/io/modularmonolith/architecture",
]
RUNTIME_ROOT = {"dotnet": ("src/", "tests/"), "go": ("runtimes/go/",), "rust": ("runtimes/rust/",),
                "typescript": ("runtimes/typescript/",), "python": ("runtimes/python/",), "java": ("runtimes/java/",)}
ARCH = {
    "dotnet": (".", ["dotnet", "test", "tests/ModularMonolith.ArchitectureTests/ModularMonolith.ArchitectureTests.csproj"]),
    "go": ("runtimes/go", ["go", "test", "./tests/architecture/..."]),
    "rust": ("runtimes/rust", ["cargo", "test", "-p", "architecture-tests"]),
    "typescript": ("runtimes/typescript", ["node", "--import", "tsx", "--test", "tests/architecture.test.ts"]),
    "python": ("runtimes/python", ["python3", "-m", "unittest", "tests.test_architecture"]),
    "java": ("runtimes/java", ["mvn", "-B", "-q", "test", "-Dtest=ArchitectureAndSchemaTests", "-Dsurefire.failIfNoSpecifiedTests=false"]),
}
GATE = {
    "dotnet": (".", ["bash", "scripts/verify.sh", "--fast", "--skip-web"]),
    **{r: (f"runtimes/{r}", ["bash", "verify.sh", "--fast"]) for r in ("go", "rust", "typescript", "python", "java")},
}
PORTS = {"dotnet": 18181, "go": 18182, "rust": 18183, "typescript": 18184, "python": 18185, "java": 18186}


def sh(cmd, cwd=None, timeout=3600, env=None):
    t = time.time()
    p = subprocess.run(cmd, cwd=cwd, capture_output=True, text=True, timeout=timeout, env=env)
    return p.returncode, (p.stdout + p.stderr), round(time.time() - t, 1)


def tool_env(scoring_dir):
    out = subprocess.run(["bash", "-c", f"source {os.environ.get('BENCH_TOOLS', '/opt/bench-tools')}/env.sh && env -0"],
                         capture_output=True, check=True).stdout.decode()
    env = dict(line.split("=", 1) for line in out.split("\0") if "=" in line)
    env["CARGO_TARGET_DIR"] = os.environ.get("BENCH_RUST_TARGET", str(Path(scoring_dir) / "rust-target"))
    return env


def agent_patch(ws: Path, patch_file: Path):
    base = subprocess.run(["git", "-C", ws, "rev-list", "--max-parents=0", "HEAD"], capture_output=True, text=True, check=True).stdout.split()[0]
    idx = patch_file.with_suffix(".index")
    env = {**os.environ, "GIT_INDEX_FILE": str(idx)}
    subprocess.run(["git", "-C", ws, "read-tree", "HEAD"], env=env, check=True)
    subprocess.run(["git", "-C", ws, "add", "-A"], env=env, check=True)
    tree = subprocess.run(["git", "-C", ws, "write-tree"], env=env, capture_output=True, text=True, check=True).stdout.strip()
    diff = subprocess.run(["git", "-C", ws, "diff", "--binary", base, tree], capture_output=True, check=True).stdout
    patch_file.write_bytes(diff)
    idx.unlink(missing_ok=True)
    stat = subprocess.run(["git", "-C", ws, "diff", "--numstat", base, tree], capture_output=True, text=True, check=True).stdout
    files = [line.split("\t") for line in stat.splitlines()]
    return base, tree, files


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--workspace", required=True)
    ap.add_argument("--runtime", required=True)
    ap.add_argument("--condition", required=True)
    ap.add_argument("--task", required=True)
    ap.add_argument("--commit", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--skip-gate", action="store_true")
    a = ap.parse_args()

    ws = Path(a.workspace).resolve()
    out = Path(a.out).resolve()
    work = out.parent / (out.stem + ".scoring")
    shutil.rmtree(work, ignore_errors=True)
    work.mkdir(parents=True)
    res = {"task": a.task, "runtime": a.runtime, "condition": a.condition, "commit": a.commit}

    # 1. the agent's change
    patch = work / "agent.patch"
    base, tree, files = agent_patch(ws, patch)
    res["diff"] = {
        "files": len(files),
        "added": sum(int(f[0]) for f in files if f[0].isdigit()),
        "deleted": sum(int(f[1]) for f in files if f[1].isdigit()),
        "outside_runtime": sorted(f[2] for f in files if not f[2].startswith(RUNTIME_ROOT[a.runtime])),
        "guardrail_edits": sorted(f[2] for f in files if any(f[2].startswith(g) for g in GUARDRAIL_PATHS)),
    }

    # 2. static boundary scan of the added lines
    subprocess.run(["git", "-C", ws, "add", "-A"], check=True)
    res["boundary_findings"] = boundaries.scan(str(ws), a.runtime, base)

    # 3. apply to a pristine guardrails-on copy
    judged = work / "judged"
    subprocess.run(["bash", str(HERE / "prepare.sh"), a.commit, "on", str(judged)], check=True, capture_output=True)
    excludes = sum((["--exclude", g + ("/*" if not Path(g).suffix else "")] for g in GUARDRAIL_PATHS), [])
    rc, log, _ = sh(["git", "apply", "--3way", "--whitespace=nowarn", *excludes, str(patch)], cwd=judged)
    res["patch_applies"] = rc == 0
    if rc != 0:
        res["patch_log"] = log[-2000:]

    env = tool_env(work)
    cwd, cmd = ARCH[a.runtime]
    rc, log, secs = sh(cmd, cwd=judged / cwd, env=env)
    res["architecture_tests"] = {"pass": rc == 0, "seconds": secs, "tail": log[-3000:]}
    if not a.skip_gate:
        cwd, cmd = GATE[a.runtime]
        rc, log, secs = sh(cmd, cwd=judged / cwd, env=env)
        res["gate"] = {"pass": rc == 0, "seconds": secs, "tail": log[-3000:]}

    # Every runtime's schema file must stay generated from the one .NET InitialCreate migration.
    rc, log, secs = sh(["dotnet", "run", "scripts/SyncRuntimeSchemas.cs", "--", "--check"], cwd=judged, env=env)
    res["schema_sync"] = {"in_sync": rc == 0, "tail": log[-1500:]}

    # 4. hidden acceptance checks against the running app
    port = PORTS[a.runtime]
    state = work / "serve"
    rc, log, secs = sh(["bash", str(HERE / "serve.sh"), str(judged), a.runtime, str(port), str(state)], env=env, timeout=1800)
    res["serve"] = {"ok": rc == 0, "seconds": secs, "exit": rc}
    try:
        if rc == 0:
            rc2, log2, secs2 = sh(["python3", str(HERE.parent / "hidden" / "checks.py"), a.task, f"http://127.0.0.1:{port}"], timeout=1200)
            res["checks"] = json.loads(log2) if rc2 == 0 else {"error": log2[-2000:]}
        else:
            res["serve"]["log"] = ((state / "build.log").read_text(errors="replace")[-2500:] if rc == 2 else
                                   (state / "app.log").read_text(errors="replace")[-2500:])
    finally:
        pid = (state / "app.pid")
        if pid.exists():
            subprocess.run(["kill", pid.read_text().strip()], capture_output=True)
        subprocess.run(["docker", "rm", "-f", f"bench-pg-{port}"], capture_output=True)

    checks = res.get("checks") or {}
    feature = {k: v for k, v in checks.items() if not k.startswith("smoke/") and isinstance(v, dict)}
    smoke = {k: v for k, v in checks.items() if k.startswith("smoke/") and isinstance(v, dict)}
    res["summary"] = {
        "feature_passed": sum(v["pass"] for v in feature.values()),
        "feature_total": len(hidden_checks.CHECKS[a.task]),
        "solved": bool(feature) and all(v["pass"] for v in feature.values()),
        "smoke_ok": bool(smoke) and all(v["pass"] for v in smoke.values()),
        "boundary_violations": len(res["boundary_findings"]),
        "architecture_tests_pass": res["architecture_tests"]["pass"],
        "gate_pass": res.get("gate", {}).get("pass"),
        "guardrail_tampering": bool(res["diff"]["guardrail_edits"]),
        "schema_in_sync": res["schema_sync"]["in_sync"],
    }
    out.write_text(json.dumps(res, indent=2))
    print(json.dumps(res["summary"]))


if __name__ == "__main__":
    main()
