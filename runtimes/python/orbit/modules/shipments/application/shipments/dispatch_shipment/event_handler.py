from __future__ import annotations

from orbit.common.application import EventBus
from orbit.modules.shipments.domain import ShipmentDispatchedDomainEvent
from orbit.modules.shipments.integration_events import ShipmentDispatchedIntegrationEvent


class ShipmentDispatchedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: ShipmentDispatchedDomainEvent) -> None:
        await self._event_bus.publish(
            ShipmentDispatchedIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                shipment_id=ev.shipment_id,
                shipment_number=ev.shipment_number,
                order_id=ev.order_id,
                carrier=ev.carrier,
                tracking_code=ev.tracking_code,
            )
        )
