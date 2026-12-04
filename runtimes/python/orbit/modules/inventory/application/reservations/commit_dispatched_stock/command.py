from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class CommitDispatchedStockCommand:
    order_id: UUID
    shipment_number: str
