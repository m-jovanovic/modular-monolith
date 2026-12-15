from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from modular_monolith.common.domain import Result
from modular_monolith.common.event_bus.events import EventBus
from modular_monolith.common.kernel import AppException, Clock
from modular_monolith.modules.orders.contracts import OrderCancelledIntegrationEvent
from modular_monolith.modules.shipments.contracts import OrderCancellationAcceptedIntegrationEvent
from modular_monolith.modules.shipments.database.shipments_db import ShipmentsDb
from modular_monolith.modules.shipments.domain import OrderCancellation, OrderCancellationAcceptedDomainEvent


@dataclass(frozen=True)
class CancelShipmentByOrderCommand:
    order_id: UUID
    order_number: str


class CancelShipmentByOrderCommandHandler:
    """Decides an order's cancellation under the order's lock: accepted while the warehouse has not started on the
    order (a Pending shipment is cancelled, and OrderCancellationAccepted tells Orders and Inventory), refused once
    picking started (nothing changes: Orders learns from shipment-fulfilment-started that the order goes on)."""

    def __init__(self, clock: Clock, db: ShipmentsDb) -> None:
        self._clock = clock
        self._db = db

    async def handle(self, command: CancelShipmentByOrderCommand) -> Result[None]:
        await self._db.lock_order(command.order_id)
        if await self._db.is_order_cancelled(command.order_id):
            return Result.success()
        shipment = await self._db.get_shipment_by_order_id(command.order_id)
        cancellation = OrderCancellation.decide(command.order_id, command.order_number, shipment, self._clock())
        if cancellation is None:
            return Result.success()
        if shipment is not None:
            self._db.update_shipment(shipment)
        await self._db.record_accepted_cancellation(cancellation)
        await self._db.save_changes()
        return Result.success()


class OrderCancelledIntegrationEventHandler:
    def __init__(self, handler: CancelShipmentByOrderCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: OrderCancelledIntegrationEvent) -> None:
        command = CancelShipmentByOrderCommand(order_id=ev.order_id, order_number=ev.order_number)
        res = await self._handler.handle(command)
        if res.is_failure:
            raise AppException("CancelShipmentByOrderCommand", res.error)


class OrderCancellationAcceptedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: OrderCancellationAcceptedDomainEvent) -> None:
        await self._event_bus.publish(
            OrderCancellationAcceptedIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                order_id=ev.order_id,
                order_number=ev.order_number,
            )
        )
