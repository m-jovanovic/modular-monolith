from __future__ import annotations

from orbit.common.application import DbQueryExecutor
from orbit.common.domain import Result
from orbit.modules.inventory.application.stock.get_stock_items.response import StockItemResponse, map_stock_row


class GetStockItemsQueryHandler:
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
        WHERE (NOT %s OR ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued))
        ORDER BY s.sku ASC
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, low_stock_only: bool = False) -> Result[list[StockItemResponse]]:
        rows = await self._db.fetch_all(self._SQL, (low_stock_only,))
        return Result.success([map_stock_row(r) for r in rows])
