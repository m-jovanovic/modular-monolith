from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class MarkOrderDeliveredCommand:
    order_id: UUID
