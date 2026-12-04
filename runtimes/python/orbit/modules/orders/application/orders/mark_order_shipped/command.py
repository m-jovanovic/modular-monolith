from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class MarkOrderShippedCommand:
    order_id: UUID
    carrier: str
    tracking_code: str
