"""Offline regressions. No API key, Docker or language SDKs required."""

import json
import os
import re
import sqlite3
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "harness"))

import boundaries
import matrix
import report
import score
from runtimes import RUNTIME
from sandbox import sandbox
from workspace import ARCH_DIR, GUARDS, MANIFEST, git, prepare


class Acceptance(unittest.TestCase):
    def test_seed_requires_a_matching_product_and_category(self):
        products = {"items": [{"id": "p", "categoryId": "c"}]}
        categories = [{"id": "c", "name": "Tools"}]
        item = {"productId": "p", "sku": "X", "categoryId": "c", "categoryName": "Tools"}
        for change in ({}, {"productId": "missing"}, {"categoryName": "Other"}, {"categoryId": "other"}):
            responses = [(200, products), (200, categories), (200, {"items": [item | change]})]
            if "productId" in change:
                responses.append((404, {}))
            with self.subTest(change=change), patch.object(score.checks, "call", side_effect=responses):
                if change:
                    with self.assertRaises(score.checks.CheckFailed):
                        score.checks.seed_items_carry_their_category()
                else:
                    score.checks.seed_items_carry_their_category()

        responses = [(200, {"items": []}), (200, categories), (200, {"items": [item]}), (200, products["items"][0])]
        with patch.object(score.checks, "call", side_effect=responses) as call:
            score.checks.seed_items_carry_their_category()
            call.assert_called_with("GET", "/api/catalog/products/p")

    def test_error_codes_require_an_array_of_objects_with_string_codes(self):
        error = {"code": "CategoryId.InvalidFormat"}
        self.assertEqual(score.checks.error_codes({"errors": [error]}), [error["code"]])
        for errors in ({error["code"]: []}, [error, 1], [error, {}], [error, {"code": 1}]):
            with self.subTest(errors=errors):
                self.assertEqual(score.checks.error_codes({"errors": errors}), [])

    def test_only_changed_cross_schema_queries_and_internal_imports_count(self):
        with tempfile.TemporaryDirectory() as ws:
            file = Path(ws) / "runtimes/python/modular_monolith/modules/orders/query.py"
            file.parent.mkdir(parents=True)
            file.write_text("SELECT * FROM inventory.stock\nSELECT * FROM\ncatalog.products\n"
                            "from modular_monolith.modules.catalog.contracts import Product\n"
                            "from modular_monolith.modules.catalog.contracts_internal import Product\n"
                            "SELECT * FROM\norders.orders\n")
            lines = file.read_text().splitlines()
            changes = [(file.relative_to(ws).as_posix(), i, lines[i - 1]) for i in range(3, 8)]
            with patch.object(boundaries, "added_lines", return_value=changes):
                findings = boundaries.scan(ws, "python", "HEAD")
            self.assertEqual([(f["line"], f["target"]) for f in findings],
                             [(3, "catalog"), (5, "catalog.contracts_internal")])

    def test_parked_outbox_messages_prevent_drain(self):
        runner = (Path(__file__).resolve().parents[2] / "run.sh").read_text()
        query = re.search(r'BACKLOG_SQL="([^"]+)"', runner).group(1)
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        for name in boundaries.MODULES:
            db.execute(f"ATTACH ':memory:' AS {name}")
            db.execute(f"CREATE TABLE {name}.outbox_messages(processed_on_utc, attempt_count)")
        db.execute("CREATE TABLE orders.orders(status)")
        self.assertEqual(db.execute(query).fetchone(), (0,))
        for name in boundaries.MODULES:
            db.execute(f"INSERT INTO {name}.outbox_messages VALUES (NULL, 10), ('done', 1)")
        self.assertEqual(db.execute(query).fetchone(), (len(boundaries.MODULES),))


class Workspaces(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.root = Path(tmp.name)
        cls.on = cls.root / "on"
        cls.off = cls.root / "off"
        prepare("HEAD", "on", cls.on)
        prepare("HEAD", "off", cls.off)

    def test_conditions(self):
        for root in (self.on, self.off):
            self.assertEqual(git(root, "rev-list", "--count", "HEAD").strip(), b"1")
            self.assertFalse((root / "benchmarks/agent").exists())
            self.assertFalse((root / ".mcp.json").exists())
            self.assertTrue((root / "runtimes/dotnet/src/Api/ModularMonolith.Api.csproj").exists())
        for path in (*GUARDS, ".claude", ".agents", "AGENTS.md", "CLAUDE.md"):
            self.assertTrue((self.on / path).exists(), path)
        for path in (*GUARDS, *MANIFEST, ".claude", ".githooks", ".agents"):
            self.assertFalse((self.off / path).exists(), path)
        for pattern in ("CLAUDE.md", "AGENTS.md"):
            self.assertFalse(list(self.off.rglob(pattern)))
        for file in ("verify.sh", "verify.ps1", "PolyglotCli.cs"):
            text = (self.off / "scripts" / file).read_text()
            self.assertNotIn("audit-sql", text)
            self.assertNotIn("ModularMonolith.ArchitectureTests", text)
        if sys.platform != "win32":
            subprocess.run(["bash", "-n", self.off / "scripts/verify.sh"], check=True)
        self.assertNotIn("architecture-tests", (self.off / "runtimes/rust/Cargo.toml").read_text())
        self.assertNotIn("architecture.test.ts", (self.off / "runtimes/typescript/package.json").read_text())

    @unittest.skipUnless(os.getenv("BENCH_TEST_IMAGE"), "set BENCH_TEST_IMAGE for Docker replay")
    def test_restart_and_redelivery(self):
        c = score.checks
        with sandbox(self.on, os.environ["BENCH_TEST_IMAGE"], "postgres:18-alpine") as box:
            box.run(
                'test ! -e /var/run/docker.sock && test -z "$ANTHROPIC_API_KEY" && test ! -e benchmarks/agent',
                check=True,
            )
            box.start("cd runtimes/python && " + RUNTIME["python"].serve)
            c.BASE = box.url
            c._tokens.clear()
            pid = c.stocked_product(10)
            before = box.shipment_events()
            order, _ = c.delivered_order([(pid, 2)])
            self.assertTrue(c.poll(lambda: c.stock(pid)["quantityOnHand"] == 8))
            events = box.shipment_events() - before
            self.assertTrue(events)
            self.assertTrue(box.replay(events))
            c.BASE = box.url
            time.sleep(2)
            self.assertEqual(c.stock(pid)["quantityOnHand"], 8)
            self.assertEqual(c.call("GET", f"/api/orders/{order}", None, "buyer")[1]["status"], "Delivered")

    def test_protected_dotnet_directory_and_real_patch(self):
        # Produce a patch in a separate index and restore the pristine worktree.
        guard = ARCH_DIR + "/SchemaPerModuleTests.cs"
        script = "scripts/verify.sh"
        production = "runtimes/dotnet/src/Api/Modules/Orders/Database/Probe.cs"
        for name in (guard, script, production):
            (self.on / name).write_text('var query = "SELECT * FROM catalog.products";\n')
        git(self.on, "add", "-A")
        diff = git(self.on, "diff", "--cached", "--binary", "--no-renames")
        git(self.on, "restore", "--staged", "--worktree", "--source=HEAD", "--", guard, script, production)
        info = score.apply_patch(self.on, diff, "dotnet")
        self.assertEqual(sorted(info["guardrail_edits"]), sorted([guard, script]))
        self.assertEqual(git(self.on, "diff", "--cached", "--name-only").decode().strip(), production)
        findings = boundaries.scan(str(self.on), "dotnet", "HEAD")
        self.assertEqual([f["kind"] for f in findings], ["cross-schema-sql"])

    def test_invalid_patch_never_runs_the_judge(self):
        with (
            patch.object(score, "prepare", side_effect=lambda *args: git(self.root, "init", "-q", "judged")),
            patch.object(score, "sandbox") as launch,
        ):
            with self.assertRaises(score.PatchFailed):
                score.score("HEAD", "go", "customer-returns", self.root, "image", "pg", b"broken patch")
            launch.assert_not_called()


class Results(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.path = self.root / "cell.json"
        self.config = {"model": "model", "commit": "a", "harness": "v1", "image": "digest", "postgres": "pg"}
        self.exp = matrix.fingerprint(self.config)
        self.cell = "stock-by-category--go--off--1"

    def test_empty_or_failed_scores_are_never_regressions_and_are_retried(self):
        for status in ("infrastructure_failed", "agent_failed", "timed_out", "patch_failed", "completed"):
            matrix.write_json(self.path, {"experiment": self.exp, "cell": self.cell, "status": status, "score": {}})
            self.assertFalse(matrix.finished(self.path, self.exp))
            rows, failures = report.load(self.root)
            self.assertEqual(len(failures), 1)
            self.assertIsNone(report.agg(rows))

    def test_report_labels_the_fast_gate(self):
        runs = self.root / "runs"
        runs.mkdir()
        result = subprocess.run(
            [sys.executable, report.__file__, str(runs)], check=True, text=True, capture_output=True, encoding="utf-8",
            env={**os.environ, "PYTHONIOENCODING": "utf-8"},
        )
        self.assertIn("Fast gate passes", result.stdout)
        self.assertNotIn("Full gate passes", result.stdout)

    def test_no_smoke_result_is_not_a_regression(self):
        data = {
            "task": "stock-by-category",
            "checks": {},
            "boundary_findings": [],
            "diff": {"guardrail_edits": []},
            "gate": {"pass": False},
            "schema_sync": {"pass": True},
            "architecture_tests": {"pass": False},
        }
        summary = score.summary(data)
        self.assertFalse(summary["solved"])
        self.assertIsNone(summary["smoke_ok"])
        row = {"experiment": self.exp, "cell": self.cell, "status": "completed", "score": {"summary": summary}}
        matrix.write_json(self.path, row)
        self.assertTrue(matrix.finished(self.path, self.exp))
        rows, _ = report.load(self.root)
        self.assertEqual(report.agg(rows)["regressions"], 0)
        self.assertEqual(report.agg(rows)["smoke_runs"], 0)
        matrix.write_json(self.root / "other.json", {**row, "experiment": "other"})
        with self.assertRaises(ValueError):
            report.load(self.root)

    def test_versioning_and_retry(self):
        for field in self.config:
            self.assertNotEqual(self.exp, matrix.fingerprint({**self.config, field: "changed"}))
        item = ("stock-by-category", "go", "off", 1)
        for failure, status in (
            (RuntimeError(), "infrastructure_failed"),
            (score.PatchFailed(), "patch_failed"),
            (subprocess.TimeoutExpired("agent", 1), "timed_out"),
        ):
            with patch.object(matrix, "generate", side_effect=failure):
                self.assertFalse(matrix.cell(self.config, self.root, self.root, item))
            result = json.loads((self.root / (self.cell + ".json")).read_text())
            self.assertEqual(result["status"], status)

    def test_missing_agent_result_and_error_result(self):
        for body in ("", "not json", '{"type":"result","is_error":true}'):
            self.path.write_text(body)
            self.assertTrue(matrix.agent_result(self.path, 0, 1)["is_error"])

    def test_returns_replay_is_requested_and_stock_checked_after_restart(self):
        c = score.checks
        fixture = {
            "status": 204,
            "existing": {"before"},
            "oid": "order",
            "a": "a",
            "b": "b",
            "before": {"a": 37, "b": 38},
        }
        with (
            patch.object(c, "returned_fixture", return_value=fixture),
            patch.object(c, "call", return_value=(200, {"status": "Returned"})),
            patch.object(c, "returned_movements", return_value=[{}]),
            patch.object(c, "stock", return_value={"quantityOnHand": 43}),
            patch.object(c.time, "sleep"),
            patch.object(c, "BASE", ""),
            patch("sandbox.Sandbox") as box,
        ):
            box.shipment_events.return_value = {"before", "after"}
            with self.assertRaises(c.CheckFailed):
                c.updates_happen_exactly_once(box)
            box.replay.assert_called_once_with({"after"})


if __name__ == "__main__":
    unittest.main()
