from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from datetime import datetime
from typing import Any
from uuid import UUID

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse

from modular_monolith.common.auth import AuthContext
from modular_monolith.common.database import PostgresQueryExecutor, Query, where_clause
from modular_monolith.common.domain import Result
from modular_monolith.common.web import format_utc, problem_response, require_permission
from modular_monolith.modules.shipments.domain import ShipmentErrors
from modular_monolith.modules.shipments.features.permissions import SHIPMENTS_MANAGE, SHIPMENTS_READ


@dataclass(frozen=True)
class ShipmentItemResponse:
    id: UUID
    product_id: UUID
    sku: str
    product_name: str
    quantity: int


@dataclass(frozen=True)
class ShipmentResponse:
    id: UUID
    shipment_number: str
    order_id: UUID
    order_number: str
    recipient_name: str
    shipping_street: str
    shipping_city: str
    shipping_country: str
    shipping_postal_code: str
    status: str
    carrier: str | None
    tracking_code: str | None
    created_at_utc: datetime
    dispatched_at_utc: datetime | None
    delivered_at_utc: datetime | None
    items: list[ShipmentItemResponse]


def map_shipment_head(h: dict[str, Any], items: list[ShipmentItemResponse]) -> ShipmentResponse:
    return ShipmentResponse(**h, items=items)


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

    def __init__(self, db: PostgresQueryExecutor) -> None:
        self._db = db

    async def handle(self, shipment_id: UUID, customer_id: UUID | None = None) -> Result[ShipmentResponse]:
        filters: list[Query] = [("s.id = %s", (shipment_id,))]
        if customer_id is not None:
            filters.append(("s.customer_id = %s", (customer_id,)))
        where, head_params = where_clause(filters)
        head_rows, item_rows = await self._db.fetch_batch(
            (self._HEAD_SQL + where, head_params), (self._ITEMS_SQL, (shipment_id,))
        )
        if not head_rows:
            return Result.failure(ShipmentErrors.not_found(shipment_id))
        head = head_rows[0]
        items = [ShipmentItemResponse(**r) for r in item_rows]
        return Result.success(map_shipment_head(head, items))


def register_get_shipment_by_id_endpoint(
    router: APIRouter, handler: Callable[[UUID, UUID | None], Awaitable[Result[ShipmentResponse]]]
) -> None:
    @router.get("/api/shipments/{shipment_id}")
    async def get_shipment_by_id(
        shipment_id: UUID,
        auth: AuthContext = Depends(require_permission(SHIPMENTS_READ)),
    ) -> Response:
        customer_id = None if SHIPMENTS_MANAGE in auth.permissions else auth.user_id
        res = await handler(shipment_id, customer_id)
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=serialize_shipment(res.value))


def serialize_shipment(s: ShipmentResponse) -> dict[str, Any]:
    return {
        "id": str(s.id),
        "shipmentNumber": s.shipment_number,
        "orderId": str(s.order_id),
        "orderNumber": s.order_number,
        "recipientName": s.recipient_name,
        "shippingStreet": s.shipping_street,
        "shippingCity": s.shipping_city,
        "shippingCountry": s.shipping_country,
        "shippingPostalCode": s.shipping_postal_code,
        "status": s.status,
        "carrier": s.carrier,
        "trackingCode": s.tracking_code,
        "createdAtUtc": format_utc(s.created_at_utc),
        "dispatchedAtUtc": format_utc(s.dispatched_at_utc),
        "deliveredAtUtc": format_utc(s.delivered_at_utc),
        "items": [
            {
                "id": str(i.id),
                "productId": str(i.product_id),
                "sku": i.sku,
                "productName": i.product_name,
                "quantity": i.quantity,
            }
            for i in s.items
        ],
    }
