from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class GetOrdersQuery:
    customer_id: UUID | None = None
    status: str | None = None
    page: int = 1
    page_size: int = 25
