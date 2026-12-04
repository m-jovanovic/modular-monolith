from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class ReleaseOrderStockCommand:
    order_id: UUID
    order_number: str
