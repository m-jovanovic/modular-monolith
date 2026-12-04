from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from decimal import Decimal
from uuid import UUID


@dataclass(frozen=True)
class OrderItemResponse:
    id: UUID
    product_id: UUID
    sku: str
    product_name: str
    quantity: int
    unit_price: Decimal
    line_total: Decimal


@dataclass(frozen=True)
class OrderResponse:
    id: UUID
    order_number: str
    customer_id: UUID
    customer_name: str
    customer_email: str
    shipping_street: str
    shipping_city: str
    shipping_country: str
    shipping_postal_code: str
    currency: str
    total_amount: Decimal
    status: str
    carrier: str | None
    tracking_code: str | None
    rejection_reason: str | None
    cancellation_reason: str | None
    created_at_utc: datetime
    updated_at_utc: datetime
    items: list[OrderItemResponse]


def map_order_head(h: dict[str, object], items: list[OrderItemResponse]) -> OrderResponse:
    return OrderResponse(
        id=h["id"],  # type: ignore[arg-type]
        order_number=str(h["order_number"]),
        customer_id=h["customer_id"],  # type: ignore[arg-type]
        customer_name=str(h["customer_name"]),
        customer_email=str(h["customer_email"]),
        shipping_street=str(h["shipping_street"]),
        shipping_city=str(h["shipping_city"]),
        shipping_country=str(h["shipping_country"]),
        shipping_postal_code=str(h["shipping_postal_code"]),
        currency=str(h["currency"]),
        total_amount=Decimal(str(h["total_amount"])),
        status=str(h["status"]),
        carrier=str(h["carrier"]) if h["carrier"] is not None else None,
        tracking_code=str(h["tracking_code"]) if h["tracking_code"] is not None else None,
        rejection_reason=str(h["rejection_reason"]) if h["rejection_reason"] is not None else None,
        cancellation_reason=str(h["cancellation_reason"]) if h["cancellation_reason"] is not None else None,
        created_at_utc=h["created_at_utc"],  # type: ignore[arg-type]
        updated_at_utc=h["updated_at_utc"],  # type: ignore[arg-type]
        items=items,
    )
