from __future__ import annotations

from decimal import Decimal
from uuid import UUID

from orbit.common.application import DbQueryExecutor
from orbit.common.domain import Result
from orbit.modules.orders.application.orders.get_order_by_id.response import (
    OrderItemResponse,
    OrderResponse,
    map_order_head,
)
from orbit.modules.orders.domain import OrderErrors


class GetOrderByIdQueryHandler:
    _HEAD_SQL = """
        SELECT
            o.id,
            o.order_number,
            o.customer_id,
            o.customer_name,
            o.customer_email,
            o.shipping_street,
            o.shipping_city,
            o.shipping_country,
            o.shipping_postal_code,
            o.currency,
            o.total_amount,
            o.status,
            o.carrier,
            o.tracking_code,
            o.rejection_reason,
            o.cancellation_reason,
            o.created_at_utc,
            o.updated_at_utc
        FROM orders.orders o
        WHERE o.id = %s AND (%s::uuid IS NULL OR o.customer_id = %s)
    """
    _ITEMS_SQL = """
        SELECT
            oi.id,
            oi.product_id,
            oi.sku,
            oi.product_name,
            oi.quantity,
            oi.unit_price,
            oi.line_total
        FROM orders.order_items oi
        WHERE oi.order_id = %s
        ORDER BY oi.sku ASC
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, order_id: UUID, customer_id: UUID | None = None) -> Result[OrderResponse]:
        head = await self._db.fetch_one(self._HEAD_SQL, (order_id, customer_id, customer_id))
        if head is None:
            return Result.failure(OrderErrors.not_found(order_id))
        item_rows = await self._db.fetch_all(self._ITEMS_SQL, (order_id,))
        items = [
            OrderItemResponse(
                id=r["id"],
                product_id=r["product_id"],
                sku=str(r["sku"]),
                product_name=str(r["product_name"]),
                quantity=int(r["quantity"]),
                unit_price=Decimal(str(r["unit_price"])),
                line_total=Decimal(str(r["line_total"])),
            )
            for r in item_rows
        ]
        return Result.success(map_order_head(head, items))
