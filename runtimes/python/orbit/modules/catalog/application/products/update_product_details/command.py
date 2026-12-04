from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID


@dataclass(frozen=True)
class UpdateProductDetailsCommand:
    product_id: UUID
    name: str
    description: str
    weight_grams: int
