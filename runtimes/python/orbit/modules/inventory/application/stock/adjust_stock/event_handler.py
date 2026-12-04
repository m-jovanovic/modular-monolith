from __future__ import annotations

from orbit.common.application import EventBus
from orbit.modules.inventory.domain import LowStockDetectedDomainEvent
from orbit.modules.inventory.integration_events import LowStockDetectedIntegrationEvent


class LowStockDetectedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: LowStockDetectedDomainEvent) -> None:
        await self._event_bus.publish(
            LowStockDetectedIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                product_id=ev.product_id,
                sku=ev.sku,
                product_name=ev.product_name,
                available_quantity=ev.available_quantity,
                reorder_threshold=ev.reorder_threshold,
            )
        )
