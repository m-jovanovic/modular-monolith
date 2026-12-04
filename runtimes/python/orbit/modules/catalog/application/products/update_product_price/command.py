from __future__ import annotations

from dataclasses import dataclass
from decimal import Decimal
from uuid import UUID


@dataclass(frozen=True)
class UpdateProductPriceCommand:
    product_id: UUID
    unit_price: Decimal
