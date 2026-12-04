from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class CancelOrderCommand:
    order_id: UUID
    reason: str
    customer_id: UUID | None = None
