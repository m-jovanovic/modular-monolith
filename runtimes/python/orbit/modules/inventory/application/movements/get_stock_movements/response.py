from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from uuid import UUID


@dataclass(frozen=True)
class StockMovementResponse:
    id: UUID
    product_id: UUID
    sku: str
    movement_type: str
    quantity_delta: int
    reference: str
    occurred_at_utc: datetime
