from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from modular_monolith.common.application import AppException, Clock
from modular_monolith.common.domain import Result
from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.orders.contracts import OrderCancelledIntegrationEvent
from modular_monolith.modules.shipments.database.shipment_repository import ShipmentRepository


@dataclass(frozen=True)
class CancelShipmentByOrderCommand:
    order_id: UUID


class CancelShipmentByOrderCommandHandler:
    def __init__(self, repo: ShipmentRepository, clock: Clock, db: ModuleDatabase) -> None:
        self._repo = repo
        self._clock = clock
        self._db = db

    async def handle(self, order_id: UUID) -> Result[None]:
        await self._repo.lock_order(order_id)
        await self._repo.record_cancellation(order_id)
        shipment = await self._repo.get_by_order_id(order_id)
        if shipment is None:
            return Result.success()

        res = shipment.cancel_before_dispatch(self._clock.now_utc())
        if res.is_failure:
            return Result.success()

        self._repo.update(shipment)
        await self._db.save_changes()
        return Result.success()


class OrderCancelledIntegrationEventHandler:
    def __init__(self, handler: CancelShipmentByOrderCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: OrderCancelledIntegrationEvent) -> None:
        res = await self._handler.handle(ev.order_id)
        if res.is_failure:
            raise AppException("CancelShipmentByOrderCommand", res.error)
