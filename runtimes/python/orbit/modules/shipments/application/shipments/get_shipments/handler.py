from __future__ import annotations

from uuid import UUID

from orbit.common.application import DbQueryExecutor
from orbit.common.domain import Result
from orbit.modules.shipments.application.shipments.get_shipment_by_id.response import (
    ShipmentItemResponse,
    ShipmentResponse,
    map_shipment_head,
)


class GetShipmentsQueryHandler:
    _HEADS_SQL = """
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
        WHERE (%s::text IS NULL OR s.status = %s::text) AND (%s::uuid IS NULL OR s.customer_id = %s)
        ORDER BY s.created_at_utc DESC
        LIMIT 100
    """
    _ITEMS_SQL = """
        SELECT
            si.shipment_id,
            si.id,
            si.product_id,
            si.sku,
            si.product_name,
            si.quantity
        FROM shipments.shipment_items si
        WHERE si.shipment_id = ANY(%s)
        ORDER BY si.sku ASC
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(
        self, status: str | None = None, customer_id: UUID | None = None
    ) -> Result[list[ShipmentResponse]]:
        clean_status = status.strip() if status and status.strip() else None
        heads = await self._db.fetch_all(self._HEADS_SQL, (clean_status, clean_status, customer_id, customer_id))
        if not heads:
            return Result.success([])

        shipment_ids = [h["id"] for h in heads]
        item_rows = await self._db.fetch_all(self._ITEMS_SQL, (shipment_ids,))
        items_by_shipment: dict[UUID, list[ShipmentItemResponse]] = {}
        for r in item_rows:
            items_by_shipment.setdefault(r["shipment_id"], []).append(
                ShipmentItemResponse(
                    id=r["id"],
                    product_id=r["product_id"],
                    sku=str(r["sku"]),
                    product_name=str(r["product_name"]),
                    quantity=int(r["quantity"]),
                )
            )
        return Result.success([map_shipment_head(h, items_by_shipment.get(h["id"], [])) for h in heads])
