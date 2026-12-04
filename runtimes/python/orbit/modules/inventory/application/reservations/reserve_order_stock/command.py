from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class ReserveOrderStockLine:
    product_id: UUID
    sku: str
    product_name: str
    quantity: int


@dataclass(frozen=True)
class ReserveOrderStockCommand:
    order_id: UUID
    order_number: str
    recipient_name: str
    shipping_street: str
    shipping_city: str
    shipping_country: str
    shipping_postal_code: str
    lines: tuple[ReserveOrderStockLine, ...]
    customer_id: UUID | None = None
