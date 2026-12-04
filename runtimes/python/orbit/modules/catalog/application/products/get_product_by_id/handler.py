from __future__ import annotations

from uuid import UUID

from orbit.common.application import DbQueryExecutor
from orbit.common.domain import Result
from orbit.modules.catalog.application.products.get_product_by_id.response import ProductResponse, map_product_row
from orbit.modules.catalog.domain import CatalogErrors


class GetProductByIdQueryHandler:
    _SQL = """
        SELECT
            p.id,
            p.category_id,
            c.name AS category_name,
            p.sku,
            p.name,
            p.description,
            p.unit_price,
            p.currency,
            p.weight_grams,
            p.initial_stock_quantity,
            p.reorder_threshold,
            p.status,
            p.created_at_utc,
            p.updated_at_utc
        FROM catalog.products p
        JOIN catalog.categories c ON c.id = p.category_id
        WHERE p.id = %s
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, product_id: UUID) -> Result[ProductResponse]:
        row = await self._db.fetch_one(self._SQL, (product_id,))
        if row is None:
            return Result.failure(CatalogErrors.product_not_found(product_id))
        return Result.success(map_product_row(row))
