from __future__ import annotations

from dataclasses import dataclass
from decimal import Decimal
from uuid import UUID


@dataclass(frozen=True)
class CreateProductCommand:
    category_id: UUID
    sku: str
    name: str
    description: str
    unit_price: Decimal
    currency: str
    weight_grams: int
    initial_stock_quantity: int
    reorder_threshold: int
    publish_immediately: bool
