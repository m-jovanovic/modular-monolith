"""Create a single-commit workspace, independent of the checkout and its history."""

from __future__ import annotations

import re
import shutil
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]
RUNTIMES = ("dotnet", "go", "rust", "typescript", "python", "java", "kotlin")
ARCH_DIR = "runtimes/dotnet/tests/ModularMonolith.ArchitectureTests"
GUARDS = (
    ARCH_DIR,
    "runtimes/go/tests/architecture",
    "runtimes/rust/crates/architecture-tests",
    "runtimes/typescript/tests/architecture.test.ts",
    "runtimes/python/tests/test_architecture.py",
    "runtimes/java/src/test/java/io/modularmonolith/architecture",
    "runtimes/kotlin/src/test/kotlin/io/modularmonolith/architecture",
)
MANIFEST = (
    "modular-monolith.json",
    "cli/create-modular-monolith/src/check.mjs",
    "cli/create-modular-monolith/src/source-scan.mjs",
    "cli/create-modular-monolith/test/check.test.mjs",
)
PROTECTED = GUARDS + (
    "scripts",
    ".github",
    ".claude",
    ".githooks",
    "cli/create-modular-monolith",
    *(f"runtimes/{r}/verify.{ext}" for r in RUNTIMES for ext in ("sh", "ps1")),
)


def git(root, *args, **kwargs):
    return subprocess.run(["git", "-C", root, *args], check=True, capture_output=True, **kwargs).stdout


def remove(path):
    if path.is_dir():
        shutil.rmtree(path)
    else:
        path.unlink(missing_ok=True)


def disable(root):
    for pattern in ("AGENTS.md", "CLAUDE.md"):
        for p in root.rglob(pattern):
            p.unlink()
    for name in (*GUARDS, *MANIFEST, ".agents", ".claude", ".githooks"):
        remove(root / name)

    def edit(name, pattern, replacement=""):
        path = root / name
        text, count = re.subn(pattern, lambda _: replacement, path.read_text(), flags=re.MULTILINE)
        if not count:
            raise ValueError(f"Unexpected layout in {name}: {pattern}")
        path.write_text(text)

    for path in ("ModularMonolith.slnx", "src/Api/ModularMonolith.Api.csproj"):
        edit("runtimes/dotnet/" + path, r"^.*ModularMonolith\.ArchitectureTests.*\n")
    for ext, noop in (("sh", "true"), ("ps1", "$null")):
        edit(
            "scripts/verify." + ext,
            r"dotnet (?:test .*ArchitectureTests\.csproj --no-build|run scripts/PolyglotCli.cs -- audit-sql --runtime \S+)",
            noop,
        )
    cli = "scripts/PolyglotCli.cs"
    edit(cli, r"^.*audit-sql.*\n")
    edit(cli, r"^static int AuditSqlAcrossRuntimes[\s\S]*?(?=^static int ScaffoldPolyglotModule)")
    edit(cli, r"^static bool LooksLikeSql[\s\S]*?(?=^static string ToSnakeCase)")
    edit("runtimes/rust/Cargo.toml", r'^.*"crates/architecture-tests",.*\n')
    edit(
        "runtimes/rust/Cargo.lock",
        r'^\[\[package\]\]\nname = "modular-monolith-architecture-tests"[\s\S]*?(?=^\[\[package\]\])',
    )
    edit("runtimes/typescript/package.json", r" tests/architecture\.test\.ts")
    # Keep the scaffolding command functional on revisions containing the manifest checker.
    entry = "cli/create-modular-monolith/src/cli.mjs"
    if "runCheckCommand" in (root / entry).read_text():
        edit(
            entry,
            r'^import .*runCheckCommand.*\n|^  if \(argv\[0\] === "check"\) \{[\s\S]*?^  \}\n|^  npx .* check \[directory\].*\n',
        )


def prepare(commit, condition, dest, repo=REPO):
    if condition not in ("on", "off"):
        raise ValueError("expected on or off")
    dest.mkdir(parents=True, exist_ok=False)
    subprocess.run(["tar", "-xf", "-", "-C", dest], input=git(repo, "archive", commit), check=True)
    for name in ("benchmarks/agent", ".mcp.json", ".github/workflows"):
        remove(dest / name)
    for name in GUARDS:
        if not (dest / name).exists():
            raise ValueError(f"Missing baseline suite: {name}")
    if condition == "off":
        disable(dest)
        for name in (*GUARDS, *MANIFEST, ".agents", ".claude", ".githooks"):
            if (dest / name).exists():
                raise ValueError(f"Guardrail still present: {name}")
    git(dest, "init", "-q", "-b", "main")
    git(dest, "config", "user.name", "Milan Jovanović")
    git(dest, "config", "user.email", "milannis.995@gmail.com")
    git(dest, "add", "-A")
    git(dest, "commit", "-q", "-m", "Benchmark baseline")
    return git(dest, "rev-parse", "HEAD").decode().strip()


if __name__ == "__main__":
    prepare(sys.argv[1], sys.argv[2], Path(sys.argv[3]))
