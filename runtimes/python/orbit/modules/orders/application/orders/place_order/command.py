from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class PlaceOrderLineRequest:
    product_id: UUID
    quantity: int


@dataclass(frozen=True)
class PlaceOrderCommand:
    customer_id: UUID
    fallback_email: str | None
    recipient_name: str | None
    shipping_street: str
    shipping_city: str
    shipping_country: str
    shipping_postal_code: str
    items: tuple[PlaceOrderLineRequest, ...]
