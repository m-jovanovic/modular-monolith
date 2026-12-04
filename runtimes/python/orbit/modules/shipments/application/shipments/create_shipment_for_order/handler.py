from __future__ import annotations

from uuid import UUID

from orbit.common.application import Clock
from orbit.common.domain import Result
from orbit.modules.shipments.application.abstractions.unit_of_work import ShipmentsUnitOfWork
from orbit.modules.shipments.application.shipments.create_shipment_for_order.command import (
    CreateShipmentForOrderCommand,
)
from orbit.modules.shipments.domain import Shipment, ShipmentRepository


class CreateShipmentForOrderCommandHandler:
    def __init__(self, repo: ShipmentRepository, clock: Clock, uow: ShipmentsUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: CreateShipmentForOrderCommand) -> Result[UUID]:
        await self._repo.lock_order(command.order_id)
        existing = await self._repo.get_by_order_id(command.order_id)
        if existing is not None:
            return Result.success(existing.id)

        shipment = Shipment.create(
            order_id=command.order_id,
            order_number=command.order_number,
            recipient_name=command.recipient_name,
            shipping_street=command.shipping_street,
            shipping_city=command.shipping_city,
            shipping_country=command.shipping_country,
            shipping_postal_code=command.shipping_postal_code,
            items=command.items,
            utc_now=self._clock.now_utc(),
        )
        if await self._repo.is_order_cancelled(command.order_id):
            shipment.cancel_before_dispatch(self._clock.now_utc())
        self._repo.insert(shipment, command.customer_id)
        await self._uow.save_changes()
        return Result.success(shipment.id)
