from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from modular_monolith.common.application import AppException, Clock
from modular_monolith.common.domain import Result
from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.orders.database.order_repository import OrderRepository
from modular_monolith.modules.shipments.contracts import ShipmentDispatchedIntegrationEvent


@dataclass(frozen=True)
class MarkOrderShippedCommand:
    order_id: UUID
    carrier: str
    tracking_code: str


class MarkOrderShippedCommandHandler:
    def __init__(self, repo: OrderRepository, clock: Clock, db: ModuleDatabase) -> None:
        self._repo = repo
        self._clock = clock
        self._db = db

    async def handle(self, order_id: UUID, carrier: str, tracking_code: str) -> Result[None]:
        order = await self._repo.get_by_id(order_id)
        if order is None:
            return Result.success()
        order.mark_shipped(carrier, tracking_code, self._clock.now_utc())
        self._repo.update(order)
        await self._db.save_changes()
        return Result.success()


class ShipmentDispatchedIntegrationEventHandler:
    def __init__(self, handler: MarkOrderShippedCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: ShipmentDispatchedIntegrationEvent) -> None:
        res = await self._handler.handle(ev.order_id, ev.carrier, ev.tracking_code)
        if res.is_failure:
            raise AppException("MarkOrderShippedCommand", res.error)
