from __future__ import annotations

from uuid import UUID

from orbit.common.application import DbQueryExecutor
from orbit.common.domain import Result
from orbit.modules.shipments.application.shipments.get_shipment_by_id.response import (
    ShipmentItemResponse,
    ShipmentResponse,
    map_shipment_head,
)
from orbit.modules.shipments.domain import ShipmentErrors


class GetShipmentByIdQueryHandler:
    _HEAD_SQL = """
        SELECT
            s.id,
            s.shipment_number,
            s.order_id,
            s.order_number,
            s.recipient_name,
            s.shipping_street,
            s.shipping_city,
            s.shipping_country,
            s.shipping_postal_code,
            s.status,
            s.carrier,
            s.tracking_code,
            s.created_at_utc,
            s.dispatched_at_utc,
            s.delivered_at_utc
        FROM shipments.shipments s
        WHERE s.id = %s AND (%s::uuid IS NULL OR s.customer_id = %s)
    """
    _ITEMS_SQL = """
        SELECT
            si.id,
            si.product_id,
            si.sku,
            si.product_name,
            si.quantity
        FROM shipments.shipment_items si
        WHERE si.shipment_id = %s
        ORDER BY si.sku ASC
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, shipment_id: UUID, customer_id: UUID | None = None) -> Result[ShipmentResponse]:
        head = await self._db.fetch_one(self._HEAD_SQL, (shipment_id, customer_id, customer_id))
        if head is None:
            return Result.failure(ShipmentErrors.not_found(shipment_id))
        item_rows = await self._db.fetch_all(self._ITEMS_SQL, (shipment_id,))
        items = [
            ShipmentItemResponse(
                id=r["id"],
                product_id=r["product_id"],
                sku=str(r["sku"]),
                product_name=str(r["product_name"]),
                quantity=int(r["quantity"]),
            )
            for r in item_rows
        ]
        return Result.success(map_shipment_head(head, items))
