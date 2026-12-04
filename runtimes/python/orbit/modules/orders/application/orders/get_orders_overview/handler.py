from __future__ import annotations

from decimal import Decimal
from uuid import UUID

from orbit.common.application import DbQueryExecutor
from orbit.common.domain import Result
from orbit.modules.orders.application.orders.get_orders_overview.response import OrdersOverviewResponse


class GetOrdersOverviewQueryHandler:
    _SQL = """
        SELECT
            COUNT(*)::int AS total_orders,
            COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS pending_stock_count,
            COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS confirmed_count,
            COUNT(*) FILTER (WHERE status = 'Shipped')::int AS shipped_count,
            COUNT(*) FILTER (WHERE status = 'Delivered')::int AS delivered_count,
            COUNT(*) FILTER (WHERE status IN ('StockRejected', 'Cancelled'))::int AS rejected_or_cancelled_count,
            COALESCE(
                SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')),
                0
            ) AS confirmed_revenue
        FROM orders.orders
        WHERE (%s::uuid IS NULL OR customer_id = %s)
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, customer_id: UUID | None = None) -> Result[OrdersOverviewResponse]:
        row = await self._db.fetch_one(self._SQL, (customer_id, customer_id))
        if row is None:
            return Result.success(OrdersOverviewResponse(0, 0, 0, 0, 0, 0, Decimal("0")))
        return Result.success(
            OrdersOverviewResponse(
                total_orders=int(row["total_orders"]),
                pending_stock_count=int(row["pending_stock_count"]),
                confirmed_count=int(row["confirmed_count"]),
                shipped_count=int(row["shipped_count"]),
                delivered_count=int(row["delivered_count"]),
                rejected_or_cancelled_count=int(row["rejected_or_cancelled_count"]),
                confirmed_revenue=Decimal(str(row["confirmed_revenue"])),
            )
        )
