from __future__ import annotations

from typing import Protocol
from uuid import UUID

from orbit.modules.catalog.domain.categories.category import Category


class CategoryRepository(Protocol):
    async def get_by_id(self, category_id: UUID) -> Category | None: ...
    async def exists_by_slug(self, slug: str) -> bool: ...
    def insert(self, category: Category) -> None: ...
