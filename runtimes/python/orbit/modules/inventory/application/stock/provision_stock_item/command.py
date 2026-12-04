from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class ProvisionStockItemCommand:
    product_id: UUID
    sku: str
    product_name: str
    initial_quantity: int
    reorder_threshold: int
