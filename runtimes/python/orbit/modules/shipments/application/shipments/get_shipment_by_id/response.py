from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from uuid import UUID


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


def map_shipment_head(h: dict[str, object], items: list[ShipmentItemResponse]) -> ShipmentResponse:
    return ShipmentResponse(
        id=h["id"],  # type: ignore[arg-type]
        shipment_number=str(h["shipment_number"]),
        order_id=h["order_id"],  # type: ignore[arg-type]
        order_number=str(h["order_number"]),
        recipient_name=str(h["recipient_name"]),
        shipping_street=str(h["shipping_street"]),
        shipping_city=str(h["shipping_city"]),
        shipping_country=str(h["shipping_country"]),
        shipping_postal_code=str(h["shipping_postal_code"]),
        status=str(h["status"]),
        carrier=str(h["carrier"]) if h["carrier"] is not None else None,
        tracking_code=str(h["tracking_code"]) if h["tracking_code"] is not None else None,
        created_at_utc=h["created_at_utc"],  # type: ignore[arg-type]
        dispatched_at_utc=h["dispatched_at_utc"],  # type: ignore[arg-type]
        delivered_at_utc=h["delivered_at_utc"],  # type: ignore[arg-type]
        items=items,
    )
