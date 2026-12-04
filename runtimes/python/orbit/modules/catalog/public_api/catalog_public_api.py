from __future__ import annotations

from collections.abc import Sequence
from typing import Protocol
from uuid import UUID

from orbit.modules.catalog.public_api.product_snapshot import ProductSnapshot


class CatalogPublicApi(Protocol):
    async def get_active_products_by_ids(self, product_ids: Sequence[UUID]) -> dict[UUID, ProductSnapshot]: ...
