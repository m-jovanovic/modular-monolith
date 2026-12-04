from __future__ import annotations

from orbit.common.application import EventBus
from orbit.modules.shipments.domain import ShipmentDeliveredDomainEvent
from orbit.modules.shipments.integration_events import ShipmentDeliveredIntegrationEvent


class ShipmentDeliveredDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: ShipmentDeliveredDomainEvent) -> None:
        await self._event_bus.publish(
            ShipmentDeliveredIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                shipment_id=ev.shipment_id,
                shipment_number=ev.shipment_number,
                order_id=ev.order_id,
                delivered_at_utc=ev.delivered_at_utc,
            )
        )
