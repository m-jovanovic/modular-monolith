from __future__ import annotations

from uuid import UUID

from orbit.common.application import Clock
from orbit.common.domain import Result
from orbit.modules.orders.application.abstractions.unit_of_work import OrdersUnitOfWork
from orbit.modules.orders.domain import OrderRepository


class RejectOrderStockCommandHandler:
    def __init__(self, repo: OrderRepository, clock: Clock, uow: OrdersUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, order_id: UUID, reason: str) -> Result[None]:
        order = await self._repo.get_by_id(order_id)
        if order is None:
            return Result.success()
        order.reject_no_stock(reason, self._clock.now_utc())
        self._repo.update(order)
        await self._uow.save_changes()
        return Result.success()
