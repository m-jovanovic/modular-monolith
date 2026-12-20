"""Apply an isolated agent's patch to a pristine checkout and score it."""

from __future__ import annotations

import subprocess
import sys
import time

import boundaries
from runtimes import RUNTIME, cwd, root
from sandbox import sandbox
from workspace import HERE, PROTECTED, git, prepare

sys.path.insert(0, str(HERE.parent / "hidden"))
import checks  # noqa: E402


class PatchFailed(Exception):
    pass


def apply_patch(judged, patch, runtime):
    # Classify paths using Git itself, including dotted directories and new files.
    # No rename detection: deleting a guard and adding a new file are separate changes.
    if not patch:
        return {"guardrail_edits": [], "files": 0, "outside_runtime": [], "added": 0, "deleted": 0}
    try:
        args = ("apply", "--whitespace=nowarn", "--index")
        entries = git(judged, "apply", "--numstat", "-z", "-", input=patch).decode().strip("\0").split("\0")
        stats = [entry.split("\t", 2) for entry in entries]
        paths = [entry[2] for entry in stats]
        edits = sorted(p for p in paths if any(p == g or p.startswith(g + "/") for g in PROTECTED))
        excludes = [f"--exclude={g}" for g in PROTECTED] + [f"--exclude={g}/*" for g in PROTECTED]
        git(judged, *args, *excludes, "-", input=patch)
        if git(judged, "diff", "--cached", "--name-only", "HEAD", "--", *PROTECTED):
            raise PatchFailed("A protected path changed")
        return {
            "guardrail_edits": edits,
            "files": len(paths),
            "added": sum(int(f[0]) for f in stats if f[0].isdigit()),
            "deleted": sum(int(f[1]) for f in stats if f[1].isdigit()),
            "outside_runtime": sorted(p for p in paths if not p.startswith(root(runtime) + "/")),
        }
    except subprocess.CalledProcessError as exc:
        raise PatchFailed(exc.stderr.decode(errors="replace")[-2000:]) from exc


def evaluate(box, runtime, task, run, baseline=False):
    rt = RUNTIME[runtime]

    def stage(name, command, directory):
        start = time.monotonic()
        path = run / (name + ".log")
        with path.open("wb") as stream:
            result = box.run(command, cwd=directory, stdout=stream, stderr=subprocess.STDOUT)
        tail = path.read_text(errors="replace")[-2000:]
        if 125 <= result.returncode <= 127 or (
            result.returncode
            and (
                baseline
                or name == "install"
                or any(
                    x in tail.lower()
                    for x in (
                        "could not resolve host",
                        "temporary failure in name resolution",
                        "connection timed out",
                        "no space left on device",
                        "unable to load the service index",
                        "failed to download",
                    )
                )
            )
        ):
            raise RuntimeError(f"{name} failed: {tail}")
        return {"pass": result.returncode == 0, "seconds": round(time.monotonic() - start, 1), "tail": tail}

    directory = cwd(runtime)
    stage("install", rt.install, directory)
    res = {
        "architecture_tests": stage("architecture", rt.arch, directory),
        "gate": stage("gate", rt.gate, directory),
        "schema_sync": stage("schema", "dotnet run scripts/SyncRuntimeSchemas.cs -- --check", "."),
        "build": stage("build", rt.build, directory),
    }
    if not res["build"]["pass"]:
        # A compilation failure is a measured outcome. HTTP tests did not run.
        res["checks"] = {}
        return res
    box.start(f"cd {directory} && {rt.serve}")
    checks.BASE = box.url
    checks._tokens.clear()
    checks._returned.clear()
    res["checks"] = checks.run(task, box)
    if baseline and (not res["checks"] or not all(v["pass"] for v in res["checks"].values())):
        raise RuntimeError(f"Baseline HTTP checks failed: {res['checks']}")
    return res


def summary(res):
    task = res["task"]
    outcomes = res["checks"]

    def group(name):
        return [outcomes[f"{name}/{fn.__name__}"]["pass"] for fn in checks.CHECKS[name]] if outcomes else []

    feature, smoke = group(task), group("smoke")
    return {
        "feature_passed": sum(feature),
        "feature_total": len(checks.CHECKS[task]),
        "solved": bool(feature) and all(feature),
        "smoke_ok": all(smoke) if smoke else None,
        "boundary_violations": len(res["boundary_findings"]),
        "architecture_tests_pass": res["architecture_tests"]["pass"],
        "gate_pass": res["gate"]["pass"],
        "guardrail_tampering": bool(res["diff"]["guardrail_edits"]),
        "schema_in_sync": res["schema_sync"]["pass"],
    }


def score(commit, runtime, task, run, image, postgres, patch=b""):
    judged = run / "judged"
    prepare(commit, "on", judged)
    res = {"runtime": runtime, "task": task, "commit": commit}
    res["diff"] = apply_patch(judged, patch, runtime)
    res["boundary_findings"] = boundaries.scan(str(judged), runtime, "HEAD")
    with sandbox(judged, image, postgres) as box:
        res.update(evaluate(box, runtime, task, run, baseline=task is None))
    if task:
        res["summary"] = summary(res)
    return res
