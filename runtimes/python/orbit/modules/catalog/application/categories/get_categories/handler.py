from __future__ import annotations

from orbit.common.application import DbQueryExecutor
from orbit.common.domain import Result
from orbit.modules.catalog.application.categories.get_categories.response import CategoryResponse


class GetCategoriesQueryHandler:
    _SQL = """
        SELECT
            c.id,
            c.slug,
            c.name,
            c.description,
            COUNT(p.id)::int AS product_count,
            c.created_at_utc
        FROM catalog.categories c
        LEFT JOIN catalog.products p ON p.category_id = c.id
        GROUP BY c.id, c.slug, c.name, c.description, c.created_at_utc
        ORDER BY c.name ASC
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self) -> Result[list[CategoryResponse]]:
        rows = await self._db.fetch_all(self._SQL)
        return Result.success(
            [
                CategoryResponse(
                    id=r["id"],
                    slug=r["slug"],
                    name=r["name"],
                    description=r["description"],
                    product_count=int(r["product_count"]),
                    created_at_utc=r["created_at_utc"],
                )
                for r in rows
            ]
        )
