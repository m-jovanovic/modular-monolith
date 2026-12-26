"""Exercise the verification scripts without installing packages or contacting a real service."""

import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


@unittest.skipUnless(os.name == "posix" and shutil.which("bash"), "Uses POSIX command probes")
class VerificationTests(unittest.TestCase):
    def setUp(self) -> None:
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.root = Path(workspace.name)
        (self.root / "modular_monolith").mkdir()
        (self.root / "tests").mkdir()
        self.coverage = self.root / ".coverage"
        self.coverage.write_bytes(b"previous run")
        for name in ("verify.sh", "verify.ps1"):
            shutil.copy(ROOT / name, self.root)
        for name, script in {
            "python": """
                case "$1" in
                    -c) case "$2" in *"$MISSING_MODULE"*) exit 1 ;; esac ;;
                esac
                printf '%s\\n' "$@" >> host.args
            """,
            "ruff": "exit 0",
            "docker": """printf '%s\\n' "$@" >> docker.args""",
        }.items():
            executable = self.root / name
            executable.write_text("#!/bin/sh\n" + script, encoding="utf-8")
            executable.chmod(0o755)
        (self.root / "python3").symlink_to("python")

    def _verify(self, *, fast: bool, missing: str = "none", db_host: str = "127.0.0.1") -> list[list[str]]:
        commands = [["bash", "verify.sh", *(["--fast"] if fast else [])]]
        if shutil.which("pwsh"):
            commands.append(["pwsh", "-NoProfile", "-File", "verify.ps1", *(["-Fast"] if fast else [])])
        env = {
            **os.environ,
            "PATH": str(self.root) + os.pathsep + os.environ["PATH"],
            "MISSING_MODULE": missing,
            "APP_TEST_DATABASE_URL": f"postgresql://localhost:127.0.0.1@{db_host}:6543/localhost?x=127.0.0.1",
            "APP_TEST_RABBITMQ_URL": "amqp://guest:localhost@localhost:5672/127.0.0.1",
        }
        runs = []
        for command in commands:
            with self.subTest(command=command, missing=missing):
                log = self.root / ("host.args" if missing == "none" else "docker.args")
                log.unlink(missing_ok=True)
                result = subprocess.run(command, cwd=self.root, env=env, capture_output=True, text=True, timeout=30)
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                self.assertEqual(b"previous run", self.coverage.read_bytes())
                self.assertTrue(log.exists(), f"Expected {log.name} in {command}")
                runs.append(log.read_text().splitlines())
        return runs

    def test_preflight_falls_back_when_a_runtime_import_is_missing(self) -> None:
        for module in ("aio_pika", "psycopg_pool"):
            for fast in (True, False):
                for args in self._verify(fast=fast, missing=module):
                    self.assertIn("python:3.15-slim", args)

    def test_only_loopback_hosts_change_in_container_urls(self) -> None:
        for host in ("127.0.0.1", "[::1]", "localhost.example.org"):
            for args in self._verify(fast=False, missing="aio_pika", db_host=host):
                expected = host if host.endswith(".org") else "host.docker.internal"
                self.assertIn(
                    f"APP_TEST_DATABASE_URL=postgresql://localhost:127.0.0.1@{expected}:6543/localhost?x=127.0.0.1",
                    args,
                )
                self.assertIn("APP_TEST_RABBITMQ_URL=amqp://guest:localhost@host.docker.internal:5672/127.0.0.1", args)

    def test_only_this_invocations_coverage_is_removed(self) -> None:
        for args in self._verify(fast=True):
            self.assertIn("unittest", args)
        for args in self._verify(fast=False):
            paths = [arg.removeprefix("--data-file=") for arg in args if arg.startswith("--data-file=")]
            self.assertEqual(2, len(paths))
            self.assertEqual(paths[0], paths[1])
            self.assertFalse(Path(paths[0]).exists())
