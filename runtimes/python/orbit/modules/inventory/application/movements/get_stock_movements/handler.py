from __future__ import annotations

from uuid import UUID

from orbit.common.application import DbQueryExecutor
from orbit.common.domain import Result
from orbit.modules.inventory.application.movements.get_stock_movements.response import StockMovementResponse


class GetStockMovementsQueryHandler:
    _SQL = """
        SELECT
            m.id,
            m.product_id,
            m.sku,
            m.movement_type,
            m.quantity_delta,
            m.reference,
            m.occurred_at_utc
        FROM inventory.stock_movements m
        WHERE (%s::uuid IS NULL OR m.product_id = %s::uuid)
        ORDER BY m.occurred_at_utc DESC
        LIMIT %s
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, product_id: UUID | None = None, limit: int = 50) -> Result[list[StockMovementResponse]]:
        clamped_limit = min(200, max(1, limit))
        rows = await self._db.fetch_all(self._SQL, (product_id, product_id, clamped_limit))
        return Result.success(
            [
                StockMovementResponse(
                    id=r["id"],
                    product_id=r["product_id"],
                    sku=str(r["sku"]),
                    movement_type=str(r["movement_type"]),
                    quantity_delta=int(r["quantity_delta"]),
                    reference=str(r["reference"]),
                    occurred_at_utc=r["occurred_at_utc"],
                )
                for r in rows
            ]
        )
