from __future__ import annotations

from uuid import UUID

from orbit.common.application import Clock, Validator
from orbit.common.domain import Result
from orbit.modules.shipments.application.abstractions.unit_of_work import ShipmentsUnitOfWork
from orbit.modules.shipments.domain import ShipmentErrors, ShipmentRepository


class ConfirmShipmentDeliveryCommandHandler:
    def __init__(self, repo: ShipmentRepository, clock: Clock, uow: ShipmentsUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, shipment_id: UUID) -> Result[None]:
        err = Validator().not_empty_uuid("ShipmentId", shipment_id).build_error()
        if err is not None:
            return Result.failure(err)

        shipment = await self._repo.get_by_id(shipment_id)
        if shipment is None:
            return Result.failure(ShipmentErrors.not_found(shipment_id))

        res = shipment.confirm_delivery(self._clock.now_utc())
        if res.is_failure:
            return res

        self._repo.update(shipment)
        await self._uow.save_changes()
        return Result.success()
