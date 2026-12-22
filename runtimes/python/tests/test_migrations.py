from __future__ import annotations

import asyncio
import os
import tempfile
import unittest
from pathlib import Path
from typing import Any

from modular_monolith.common.migrations import apply_module_schema, load_migrations

TEST_DB_URL = os.environ.get("APP_TEST_DATABASE_URL", "").strip()

SCHEMA = "migration_test"
BASELINE = """
CREATE SCHEMA IF NOT EXISTS migration_test;
CREATE TABLE IF NOT EXISTS migration_test."__EFMigrationsHistory" (
    migration_id character varying(150) NOT NULL PRIMARY KEY,
    product_version character varying(32) NOT NULL
);
CREATE TABLE IF NOT EXISTS migration_test.widgets (id integer PRIMARY KEY, legacy text NULL);
INSERT INTO migration_test."__EFMigrationsHistory" (migration_id, product_version)
VALUES ('20260101000000_InitialCreate', '11.0.0')
ON CONFLICT DO NOTHING;
"""
ADD_COLOR = "ALTER TABLE migration_test.widgets ADD COLUMN color text NOT NULL DEFAULT 'red';\n-- 100% done\n"
DROP_LEGACY = (
    "ALTER TABLE migration_test.widgets DROP COLUMN legacy;\nINSERT INTO migration_test.widgets (id) VALUES (100);"
)
FAILS_HALFWAY = "INSERT INTO migration_test.widgets (id) VALUES (200);\nSELECT 1 / 0;"

APPLIED = (
    "SELECT string_agg(migration_id, ',' ORDER BY migration_id) AS v FROM migration_test.\"__EFMigrationsHistory\""
)
WIDGETS = "SELECT coalesce(string_agg(id::text, ',' ORDER BY id), '') AS v FROM migration_test.widgets"


class _MigrationFolderCase(unittest.IsolatedAsyncioTestCase):
    def folder(self, migrations: dict[str, str] | None = None, baseline: str = BASELINE) -> Path:
        """A module's database folder: the baseline plus the given numbered files, written byte for byte."""
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        for name, sql in {"schema.sql": baseline, **(migrations or {})}.items():
            Path(temp.name, name).write_bytes(sql.encode())
        return Path(temp.name)


class MigrationFileTests(_MigrationFolderCase):
    async def test_files_must_be_numbered_from_0002_without_gaps(self) -> None:
        loaded = load_migrations(self.folder({"0002_a.sql": ADD_COLOR, "0003_b.sql": DROP_LEGACY, "readme.txt": ""}))
        self.assertEqual(["20260101000000_InitialCreate", "0002_a", "0003_b"], [m.id for m in loaded])

        for unexpected, names in {
            "0003_b.sql": ["0003_b.sql"],
            "0002_b.sql": ["0002_a.sql", "0002_b.sql"],
            "0004_c.sql": ["0002_a.sql", "0004_c.sql"],
            "0001_a.sql": ["0001_a.sql"],
            "0002-A.sql": ["0002-A.sql"],
            "color.sql": ["color.sql"],
        }.items():
            with self.subTest(names), self.assertRaisesRegex(RuntimeError, f"Unexpected migration file {unexpected}"):
                load_migrations(self.folder(dict.fromkeys(names, ADD_COLOR)))

    async def test_a_baseline_must_record_its_own_id(self) -> None:
        folder = self.folder(baseline="CREATE SCHEMA IF NOT EXISTS migration_test;")
        with self.assertRaisesRegex(RuntimeError, "Schema 'migration_test': schema.sql must end by inserting its own"):
            await apply_module_schema(None, SCHEMA, folder)


@unittest.skipUnless(TEST_DB_URL, "Set APP_TEST_DATABASE_URL to run PostgreSQL-backed integration tests.")
class MigrationDatabaseTests(_MigrationFolderCase):
    async def asyncSetUp(self) -> None:
        from modular_monolith.common.database import create_async_pool

        self.pool: Any = create_async_pool(TEST_DB_URL, max_size=4)
        await self.pool.open()
        self.addAsyncCleanup(self.pool.close)
        await self.execute("DROP SCHEMA IF EXISTS migration_test CASCADE")
        self.addAsyncCleanup(self.execute, "DROP SCHEMA IF EXISTS migration_test CASCADE")

    async def execute(self, sql: str) -> None:
        async with self.pool.connection() as conn:
            await conn.execute(sql)

    async def value(self, sql: str) -> Any:
        async with self.pool.connection() as conn:
            row = await (await conn.execute(sql)).fetchone()
        return row["v"]

    async def migrate(self, migrations: dict[str, str], baseline: str = BASELINE) -> None:
        await apply_module_schema(self.pool, SCHEMA, self.folder(migrations, baseline))

    async def test_migrations_run_in_order_on_a_fresh_database_and_only_once(self) -> None:
        migrations = {"0002_add_color.sql": ADD_COLOR, "0003_drop_legacy.sql": DROP_LEGACY}
        await self.migrate(migrations)
        self.assertEqual("0002_add_color,0003_drop_legacy,20260101000000_InitialCreate", await self.value(APPLIED))
        hashed = 'SELECT count(*) AS v FROM migration_test."__EFMigrationsHistory" WHERE length(checksum) = 64'
        self.assertEqual(3, await self.value(hashed))

        # None of the additive statements can run twice, and re-running the baseline would recreate what they dropped.
        await self.migrate(migrations)
        self.assertEqual("100", await self.value(WIDGETS))
        columns = (
            "SELECT string_agg(column_name, ',' ORDER BY column_name) AS v FROM information_schema.columns "
            "WHERE table_schema = 'migration_test' AND table_name = 'widgets'"
        )
        self.assertEqual("color,id", await self.value(columns))

    async def test_an_existing_database_keeps_its_rows_and_gets_only_the_new_migration(self) -> None:
        # What EF Core or an older version leaves behind: the baseline, no checksum column, and a migration this
        # runtime does not know.
        await self.execute(BASELINE)
        await self.execute("INSERT INTO migration_test.widgets (id) VALUES (1), (2)")
        await self.execute(
            "INSERT INTO migration_test.\"__EFMigrationsHistory\" VALUES ('20270101000000_AddedByEfCore', '11.0.0')"
        )

        await self.migrate({"0002_add_color.sql": ADD_COLOR})
        self.assertEqual("1,2", await self.value(WIDGETS))
        self.assertEqual("red,red", await self.value("SELECT string_agg(color, ',') AS v FROM migration_test.widgets"))
        self.assertEqual(
            "0002_add_color,20260101000000_InitialCreate,20270101000000_AddedByEfCore", await self.value(APPLIED)
        )
        unhashed = 'SELECT migration_id AS v FROM migration_test."__EFMigrationsHistory" WHERE checksum IS NULL'
        self.assertEqual("20270101000000_AddedByEfCore", await self.value(unhashed))

    async def test_an_edited_migration_is_refused_and_line_endings_are_not_an_edit(self) -> None:
        await self.migrate({"0002_add_color.sql": ADD_COLOR})
        await self.migrate({"0002_add_color.sql": ADD_COLOR.replace("\n", "\r\n")}, BASELINE.replace("\n", "\r\n"))

        for edited, color, baseline in (
            ("0002_add_color", ADD_COLOR.replace("red", "blue"), BASELINE),
            ("20260101000000_InitialCreate", ADD_COLOR, BASELINE.replace("legacy text", "legacy integer")),
        ):
            with self.subTest(edited), self.assertRaises(RuntimeError) as caught:
                await self.migrate({"0002_add_color.sql": color}, baseline)
            for part in ("migration_test", f"{edited} was edited", "0003_<name>", "disposable local database"):
                self.assertIn(part, str(caught.exception))

    async def test_a_failing_migration_rolls_back_and_keeps_the_earlier_ones(self) -> None:
        with self.assertRaisesRegex(RuntimeError, "0003_fails failed and was rolled back"):
            await self.migrate({"0002_add_color.sql": ADD_COLOR, "0003_fails.sql": FAILS_HALFWAY})
        self.assertEqual("0002_add_color,20260101000000_InitialCreate", await self.value(APPLIED))
        self.assertEqual("", await self.value(WIDGETS))

        await self.migrate({"0002_add_color.sql": ADD_COLOR, "0003_fails.sql": DROP_LEGACY})
        self.assertEqual("100", await self.value(WIDGETS))

    async def test_instances_starting_together_apply_each_migration_once(self) -> None:
        migrations = {"0002_add_color.sql": ADD_COLOR, "0003_drop_legacy.sql": DROP_LEGACY}
        await asyncio.gather(*(self.migrate(migrations) for _ in range(4)))
        self.assertEqual("0002_add_color,0003_drop_legacy,20260101000000_InitialCreate", await self.value(APPLIED))
        self.assertEqual("100", await self.value(WIDGETS))


if __name__ == "__main__":
    unittest.main()
