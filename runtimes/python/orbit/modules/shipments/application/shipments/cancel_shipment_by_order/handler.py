from __future__ import annotations

from uuid import UUID

from orbit.common.application import Clock
from orbit.common.domain import Result
from orbit.modules.shipments.application.abstractions.unit_of_work import ShipmentsUnitOfWork
from orbit.modules.shipments.domain import ShipmentRepository


class CancelShipmentByOrderCommandHandler:
    def __init__(self, repo: ShipmentRepository, clock: Clock, uow: ShipmentsUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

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
        await self._uow.save_changes()
        return Result.success()
