from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class GetStockMovementsQuery:
    product_id: UUID | None = None
    limit: int = 50
