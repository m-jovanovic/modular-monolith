"""Pinned, resumable experiments. Never turn an orchestration error into a feature score."""

from __future__ import annotations

import argparse
import concurrent.futures
import hashlib
import json
import os
import shlex
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

from runtimes import RUNTIME, root
from sandbox import image_id, sandbox
from score import PatchFailed, score
from workspace import HERE, REPO, RUNTIMES, git, prepare

TASKS = ("stock-by-category", "discontinue-guard", "customer-returns")
AGENT = HERE.parent
# HTTP probes share a process-local token cache and endpoint.
judge_lock = threading.Lock()


def fingerprint(config):
    return hashlib.sha256(json.dumps(config, sort_keys=True).encode()).hexdigest()[:20]


def harness_version():
    files = [AGENT / "prompt.md", AGENT / "Dockerfile", AGENT / "setup-toolchains.sh"]
    for folder in ("harness", "hidden", "tasks"):
        files.extend(p for p in (AGENT / folder).glob("*") if p.is_file() and p.suffix in (".md", ".sh", ".py"))
    return fingerprint({str(f.relative_to(AGENT)): hashlib.sha256(f.read_bytes()).hexdigest() for f in files})


def write_json(path, data):
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, indent=2))
    tmp.replace(path)


def finished(path, experiment):
    if not path.exists():
        return False
    try:
        data = json.loads(path.read_text())
        return (
            data.get("experiment") == experiment
            and data.get("status") == "completed"
            and bool(data.get("score", {}).get("summary"))
        )
    except ValueError:
        return False


def agent_result(log, rc, seconds):
    result, tools = {}, {}
    for line in log.read_text(errors="replace").splitlines():
        try:
            event = json.loads(line)
        except ValueError:
            continue
        if event.get("type") == "result":
            result = event
        elif event.get("type") == "assistant":
            for item in event["message"]["content"]:
                if item.get("type") == "tool_use":
                    tools[item["name"]] = tools.get(item["name"], 0) + 1
    usage = result.get("usage", {})
    return {
        "exit": rc,
        "wall_seconds": round(seconds),
        "is_error": not result or result.get("is_error", False),
        "num_turns": result.get("num_turns"),
        "cost_usd": result.get("total_cost_usd"),
        "tool_calls": tools,
        "input_tokens": usage.get("input_tokens"),
        "output_tokens": usage.get("output_tokens"),
        "cache_read_tokens": usage.get("cache_read_input_tokens"),
        "cache_write_tokens": usage.get("cache_creation_input_tokens"),
    }


def generate(config, task, runtime, condition, run, record):
    workspace = run / "workspace"
    base = prepare(config["commit"], condition, workspace)
    prompt = (AGENT / "prompt.md").read_text().replace("{{RUNTIME_LABEL}}", RUNTIME[runtime].label)
    prompt = prompt.replace("{{RUNTIME_PATH}}", root(runtime) + "/").replace(
        "{{TASK}}", (AGENT / "tasks" / (task + ".md")).read_text()
    )
    (run / "prompt.txt").write_text(prompt)
    command = shlex.join(
        [
            "claude",
            "-p",
            prompt,
            "--model",
            config["model"],
            "--max-turns",
            str(config["turns"]),
            "--permission-mode",
            "bypassPermissions",
            "--output-format",
            "stream-json",
            "--verbose",
        ]
    )
    transcript = run / "transcript.jsonl"
    with sandbox(workspace, config["image"], config["postgres"]) as box:
        start = time.monotonic()
        with transcript.open("wb") as out, (run / "stderr.log").open("wb") as err:
            result = box.run(
                command, extra=("-e", "ANTHROPIC_API_KEY"), timeout=config["timeout"], stdout=out, stderr=err
            )
        record["agent"] = agent_result(transcript, result.returncode, time.monotonic() - start)
        if result.returncode or record["agent"]["is_error"]:
            record["status"] = "timed_out" if result.returncode == 124 else "agent_failed"
            return None
        # Only the patch crosses into the judge. No agent-written Git metadata or hooks run on the host.
        patch = box.run(
            f"git add -A && git diff --no-renames --binary --cached {base}", capture_output=True, check=True
        ).stdout
        (run / "agent.patch").write_bytes(patch)
        return patch


def cell(config, out, work, item):
    task, runtime, condition, rep = item
    name = f"{task}--{runtime}--{condition}--{rep}"
    path = out / (name + ".json")
    experiment = fingerprint(config)
    if finished(path, experiment):
        return True
    run = Path(tempfile.mkdtemp(prefix=name + "-", dir=work))
    record = {"cell": name, "experiment": experiment, "model": config["model"], "status": "infrastructure_failed"}
    print("run", name, run, flush=True)
    try:
        patch = generate(config, task, runtime, condition, run, record)
        if patch is not None:
            with judge_lock:
                record["score"] = score(
                    config["commit"], runtime, task, run, config["image"], config["postgres"], patch
                )
            record["status"] = "completed"
    except PatchFailed as e:
        record.update(status="patch_failed", error=str(e))
    except subprocess.TimeoutExpired:
        record.update(status="timed_out")
    except Exception as e:  # noqa: BLE001 - preserve a retryable result for each worker
        record.update(status="infrastructure_failed", error=str(e))
    write_json(path, record)
    print(name, record["status"], flush=True)
    return record["status"] == "completed"


def preflight(config, work):
    # Every selected runtime must pass its own checks and the HTTP regression suite before spending tokens.
    with tempfile.TemporaryDirectory(dir=work) as tmp:
        prepare(config["commit"], "off", Path(tmp) / "off")
    for runtime in config["runtimes"]:
        print("preflight", runtime, flush=True)
        run = Path(tempfile.mkdtemp(prefix="baseline-" + runtime + "-", dir=work))
        result = score(config["commit"], runtime, None, run, config["image"], config["postgres"])
        write_json(run / "baseline.json", result)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--commit", default="origin/main")
    parser.add_argument("--jobs", type=int, default=2)
    parser.add_argument("--reps", type=int, default=1)
    parser.add_argument("--preflight-only", action="store_true")
    choices = {"tasks": TASKS, "runtimes": RUNTIMES, "conditions": ("on", "off")}
    for key, allowed in choices.items():
        parser.add_argument("--" + key, default=",".join(allowed))
    args = parser.parse_args()
    if min(args.jobs, args.reps) < 1:
        parser.error("jobs and reps must be positive")
    if not args.preflight_only and not os.getenv("ANTHROPIC_API_KEY"):
        parser.error("set ANTHROPIC_API_KEY or use --preflight-only")
    selection = {}
    for key, allowed in choices.items():
        values = getattr(args, key).split(",")
        if set(values) - set(allowed) or len(values) != len(set(values)):
            parser.error(f"expected unique {key} from {allowed}")
        selection[key] = values
    config = dict(
        **selection,
        repetitions=args.reps,
        commit=git(REPO, "rev-parse", "--verify", "--end-of-options", args.commit + "^{commit}").decode().strip(),
        harness=harness_version(),
        model=os.getenv("BENCH_MODEL", "claude-sonnet-5-5"),
        image=image_id(os.getenv("BENCH_IMAGE", "mm-bench:local")),
        postgres=image_id("postgres:18-alpine"),
        turns=int(os.getenv("BENCH_MAX_TURNS", "200")),
        timeout=int(os.getenv("BENCH_TIMEOUT", "5400")),
    )
    exp = fingerprint(config)
    work = Path(os.getenv("BENCH_WORK", Path.home() / "bench")) / exp
    work.mkdir(parents=True, exist_ok=True)
    preflight(config, work)
    if args.preflight_only:
        return 0
    out = AGENT / "results" / exp / "runs"
    out.mkdir(parents=True, exist_ok=True)
    write_json(out.parent / "experiment.json", config)
    items = [
        (t, r, c, n)
        for n in range(1, args.reps + 1)
        for t in config["tasks"]
        for r in config["runtimes"]
        for c in config["conditions"]
    ]
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.jobs) as pool:
        success = list(pool.map(lambda item: cell(config, out, work, item), items))
    with (out.parent / "summary.md").open("w") as f:
        subprocess.run([sys.executable, HERE / "report.py", out], stdout=f, check=True)
    print(out.parent)
    return 0 if all(success) else 1


if __name__ == "__main__":
    sys.exit(main())
