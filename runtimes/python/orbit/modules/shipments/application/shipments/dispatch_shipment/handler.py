from __future__ import annotations

from orbit.common.application import Clock, Validator
from orbit.common.domain import Result
from orbit.modules.shipments.application.abstractions.unit_of_work import ShipmentsUnitOfWork
from orbit.modules.shipments.application.shipments.dispatch_shipment.command import DispatchShipmentCommand
from orbit.modules.shipments.domain import ShipmentErrors, ShipmentRepository


class DispatchShipmentCommandHandler:
    def __init__(self, repo: ShipmentRepository, clock: Clock, uow: ShipmentsUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: DispatchShipmentCommand) -> Result[None]:
        err = (
            Validator()
            .not_empty_uuid("ShipmentId", command.shipment_id)
            .not_empty("Carrier", command.carrier)
            .max_length("Carrier", command.carrier, 80)
            .max_length("TrackingCode", command.tracking_code, 80)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        shipment = await self._repo.get_by_id(command.shipment_id)
        if shipment is None:
            return Result.failure(ShipmentErrors.not_found(command.shipment_id))

        res = shipment.dispatch(command.carrier, command.tracking_code, self._clock.now_utc())
        if res.is_failure:
            return res

        self._repo.update(shipment)
        await self._uow.save_changes()
        return Result.success()
