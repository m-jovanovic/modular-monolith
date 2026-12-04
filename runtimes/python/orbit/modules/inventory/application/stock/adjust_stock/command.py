from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class AdjustStockCommand:
    product_id: UUID
    quantity_delta: int
    reorder_threshold: int | None
    reason: str
