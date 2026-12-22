from __future__ import annotations

import hashlib
import re
from dataclasses import dataclass
from importlib.resources.abc import Traversable
from typing import Any

MIGRATION_LOCK_KEY = "modular-monolith:migrations"
"""Serialises schema migrations across every runtime and instance that shares the database."""

BASELINE_FILE = "schema.sql"
_BASELINE_ID = re.compile(r'"__EFMigrationsHistory" \(migration_id, product_version\)\s+VALUES \(\'([^\']+)\'')
"""The history row that the baseline itself records, the one EF Core writes for InitialCreate."""
_MIGRATION_FILE = re.compile(r"(\d{4}_[a-z0-9_]+)\.sql", re.ASCII)


@dataclass(frozen=True)
class Migration:
    id: str
    sql: str

    @property
    def checksum(self) -> str:
        """SHA-256 of the SQL without surrounding whitespace and with LF line endings, so a Windows checkout and
        every runtime get the same value."""
        return hashlib.sha256(self.sql.replace("\r\n", "\n").strip(" \t\n").encode()).hexdigest()


def load_migrations(folder: Traversable) -> list[Migration]:
    """The baseline followed by the numbered migrations, which must run from 0002 without gaps."""
    baseline = folder.joinpath(BASELINE_FILE).read_text(encoding="utf-8")
    baseline_id = _BASELINE_ID.search(baseline)
    if baseline_id is None:
        raise RuntimeError(f'{BASELINE_FILE} must end by inserting its own id into "__EFMigrationsHistory".')
    migrations = [Migration(baseline_id.group(1), baseline)]

    names = sorted(entry.name for entry in folder.iterdir() if entry.name.endswith(".sql"))
    for name in names:
        if name == BASELINE_FILE:
            continue
        match = _MIGRATION_FILE.fullmatch(name)
        number = f"{len(migrations) + 1:04d}"
        if match is None or not name.startswith(f"{number}_"):
            raise RuntimeError(
                f"Unexpected migration file {name}: migrations are named NNNN_snake_case_name.sql and numbered from "
                f"0002 without gaps or duplicates, so the next one here is {number}_<name>.sql."
            )
        migrations.append(Migration(match.group(1), folder.joinpath(name).read_text(encoding="utf-8")))
    return migrations


async def apply_module_schema(pool: Any, schema: str, folder: Traversable) -> None:
    """Brings a module's schema up to date: first the baseline (schema.sql), then the numbered migrations next to
    it (0002_name.sql, 0003_name.sql, ...) in order. Each one runs once per database, in its own transaction
    together with its row in `<schema>."__EFMigrationsHistory"`, the table EF Core uses, so any runtime can start on
    a database another runtime created. A migration that was edited after it was applied is an error."""
    try:
        migrations = load_migrations(folder)
        for migration in migrations:
            await _apply_migration(pool, schema, migration, next_number=len(migrations) + 1)
    except Exception as exc:
        raise RuntimeError(f"Schema '{schema}': {exc}") from exc


async def _apply_migration(pool: Any, schema: str, migration: Migration, next_number: int) -> None:
    """Runs one migration unless the history already holds it. The advisory lock lasts until the transaction ends
    and the history is read under it, so of several instances starting together one runs it."""
    history = f'"{schema}"."__EFMigrationsHistory"'
    # EF Core creates the history table without this column and names the columns it writes, so it is not affected.
    add_checksum = f"ALTER TABLE {history} ADD COLUMN IF NOT EXISTS checksum character varying(64) NULL"

    async with pool.connection() as conn, conn.transaction(), conn.cursor() as cur:
        await cur.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s, 0))", (MIGRATION_LOCK_KEY,))
        await cur.execute("SELECT to_regclass(%s) IS NOT NULL AS history_exists", (history,))
        if (await cur.fetchone())["history_exists"]:
            await cur.execute(add_checksum)
            await cur.execute(f"SELECT checksum FROM {history} WHERE migration_id = %s", (migration.id,))
            applied = await cur.fetchone()
            if applied is not None and applied["checksum"] is None:
                # Applied by EF Core or by a version that kept no checksums.
                await cur.execute(
                    f"UPDATE {history} SET checksum = %s WHERE migration_id = %s", (migration.checksum, migration.id)
                )
            elif applied is not None and applied["checksum"] != migration.checksum:
                raise RuntimeError(
                    f"migration {migration.id} was edited after this database applied it, so the edit was not "
                    f"applied. Restore the original file and put the change in a new migration "
                    f"({next_number:04d}_<name>). Only if this is a disposable local database, recreate it instead."
                )
            if applied is not None:
                return

        try:
            await cur.execute(migration.sql)
        except Exception as exc:
            raise RuntimeError(f"migration {migration.id} failed and was rolled back: {exc}") from exc
        await cur.execute(add_checksum)
        # The baseline has already inserted its own row.
        await cur.execute(
            f"INSERT INTO {history} (migration_id, product_version, checksum) VALUES (%s, 'sql', %s) "
            "ON CONFLICT (migration_id) DO UPDATE SET checksum = EXCLUDED.checksum",
            (migration.id, migration.checksum),
        )
