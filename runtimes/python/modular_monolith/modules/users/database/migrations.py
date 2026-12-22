from __future__ import annotations

from importlib.resources import files
from typing import Any

from modular_monolith.common.migrations import apply_module_schema
from modular_monolith.modules.users.database.schema import USERS_SCHEMA


async def apply_users_migrations(pool: Any) -> None:
    """Applies the module's baseline (schema.sql) and the numbered migrations next to it (0002_add_column.sql, ...)."""
    await apply_module_schema(pool, USERS_SCHEMA, files(__package__))
