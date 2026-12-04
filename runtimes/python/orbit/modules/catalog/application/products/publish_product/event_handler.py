from __future__ import annotations

from orbit.common.application import EventBus
from orbit.modules.catalog.domain import ProductPublishedDomainEvent
from orbit.modules.catalog.integration_events import ProductPublishedIntegrationEvent


class ProductPublishedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: ProductPublishedDomainEvent) -> None:
        await self._event_bus.publish(
            ProductPublishedIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                product_id=ev.product_id,
                sku=ev.sku,
                name=ev.name,
                unit_price=ev.unit_price,
                currency=ev.currency,
                initial_stock_quantity=ev.initial_stock_quantity,
                reorder_threshold=ev.reorder_threshold,
            )
        )
