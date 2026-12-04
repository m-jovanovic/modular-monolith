from __future__ import annotations

from orbit.common.application import EventBus
from orbit.modules.catalog.domain import ProductDiscontinuedDomainEvent
from orbit.modules.catalog.integration_events import ProductDiscontinuedIntegrationEvent


class ProductDiscontinuedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: ProductDiscontinuedDomainEvent) -> None:
        await self._event_bus.publish(
            ProductDiscontinuedIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                product_id=ev.product_id,
                sku=ev.sku,
            )
        )
