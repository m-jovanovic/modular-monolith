from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from modular_monolith.common.application import AppException, Clock
from modular_monolith.common.domain import Result
from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.inventory.contracts import OrderStockRejectedIntegrationEvent
from modular_monolith.modules.orders.database.order_repository import OrderRepository


@dataclass(frozen=True)
class RejectOrderStockCommand:
    order_id: UUID
    reason: str


class RejectOrderStockCommandHandler:
    def __init__(self, repo: OrderRepository, clock: Clock, db: ModuleDatabase) -> None:
        self._repo = repo
        self._clock = clock
        self._db = db

    async def handle(self, order_id: UUID, reason: str) -> Result[None]:
        order = await self._repo.get_by_id(order_id)
        if order is None:
            return Result.success()
        order.reject_no_stock(reason, self._clock.now_utc())
        self._repo.update(order)
        await self._db.save_changes()
        return Result.success()


class OrderStockRejectedIntegrationEventHandler:
    def __init__(self, handler: RejectOrderStockCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: OrderStockRejectedIntegrationEvent) -> None:
        res = await self._handler.handle(ev.order_id, ev.reason)
        if res.is_failure:
            raise AppException("RejectOrderStockCommand", res.error)
