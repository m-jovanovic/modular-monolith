from __future__ import annotations

from importlib.resources import files
from typing import Any

from modular_monolith.common.migrations import apply_module_schema
from modular_monolith.modules.inventory.database.schema import INVENTORY_SCHEMA


async def apply_inventory_migrations(pool: Any) -> None:
    """Applies the module's baseline (schema.sql) and the numbered migrations next to it (0002_add_column.sql, ...)."""
    await apply_module_schema(pool, INVENTORY_SCHEMA, files(__package__))
