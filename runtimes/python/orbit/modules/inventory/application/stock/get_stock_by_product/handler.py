from __future__ import annotations

from uuid import UUID

from orbit.common.application import DbQueryExecutor
from orbit.common.domain import Result
from orbit.modules.inventory.application.stock.get_stock_items.response import StockItemResponse, map_stock_row
from orbit.modules.inventory.domain import InventoryErrors


class GetStockByProductQueryHandler:
    _SQL = """
        SELECT
            s.id,
            s.product_id,
            s.sku,
            s.product_name,
            s.quantity_on_hand,
            s.quantity_reserved,
            (s.quantity_on_hand - s.quantity_reserved) AS available_quantity,
            s.reorder_threshold,
            (
                (s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold
                AND NOT s.is_discontinued
            ) AS is_low_stock,
            s.is_discontinued,
            s.updated_at_utc
        FROM inventory.stock_items s
        WHERE s.product_id = %s
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, product_id: UUID) -> Result[StockItemResponse]:
        row = await self._db.fetch_one(self._SQL, (product_id,))
        if row is None:
            return Result.failure(InventoryErrors.stock_item_not_found(product_id))
        return Result.success(map_stock_row(row))
