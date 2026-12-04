from __future__ import annotations

from typing import Protocol
from uuid import UUID

from orbit.modules.orders.domain.orders.order import Order


class OrderRepository(Protocol):
    async def get_by_id(self, order_id: UUID) -> Order | None: ...
    def insert(self, order: Order) -> None: ...
    def update(self, order: Order) -> None: ...
