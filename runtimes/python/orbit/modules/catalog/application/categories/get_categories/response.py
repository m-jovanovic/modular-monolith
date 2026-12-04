from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from uuid import UUID


@dataclass(frozen=True)
class CategoryResponse:
    id: UUID
    slug: str
    name: str
    description: str
    product_count: int
    created_at_utc: datetime
