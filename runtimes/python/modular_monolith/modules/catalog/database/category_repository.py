from __future__ import annotations

from typing import Any
from uuid import UUID

from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.catalog.domain import Category


class CategoryRepository:
    _SELECT_BY_ID = "SELECT id, slug, name, description, created_at_utc FROM catalog.categories WHERE id = %s"
    _EXISTS_BY_SLUG = "SELECT 1 FROM catalog.categories WHERE slug = %s LIMIT 1"
    _INSERT = """
        INSERT INTO catalog.categories (id, slug, name, description, created_at_utc)
        VALUES (%s, %s, %s, %s, %s)
    """

    def __init__(self, module_db: ModuleDatabase) -> None:
        self._db = module_db

    async def get_by_id(self, category_id: UUID) -> Category | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT_BY_ID, (category_id,))
            row = await cur.fetchone()
        if row is None:
            return None
        cat = Category(
            category_id=row["id"],
            slug=row["slug"],
            name=row["name"],
            description=row["description"],
            created_at_utc=row["created_at_utc"],
        )
        scope.track(cat)
        return cat

    async def exists_by_slug(self, slug: str) -> bool:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._EXISTS_BY_SLUG, (slug,))
            return await cur.fetchone() is not None

    def insert(self, category: Category) -> None:
        scope = self._db.require_scope()
        scope.track(category)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._INSERT,
                    (category.id, category.slug, category.name, category.description, category.created_at_utc),
                )

        scope.stage(_op)
