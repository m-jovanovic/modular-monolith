from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass
from decimal import Decimal
from typing import Protocol
from uuid import UUID


@dataclass(frozen=True)
class ProductSnapshot:
    product_id: UUID
    sku: str
    name: str
    unit_price: Decimal
    currency: str
    weight_grams: int


class CatalogPublicApi(Protocol):
    async def get_active_products_by_ids(self, product_ids: Sequence[UUID]) -> dict[UUID, ProductSnapshot]: ...
