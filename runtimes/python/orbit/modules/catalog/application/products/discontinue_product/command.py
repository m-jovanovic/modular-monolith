from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class DiscontinueProductCommand:
    product_id: UUID
