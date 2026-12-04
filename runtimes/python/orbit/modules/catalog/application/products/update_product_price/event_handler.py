from __future__ import annotations

from orbit.common.application import EventBus
from orbit.modules.catalog.domain import ProductPriceUpdatedDomainEvent
from orbit.modules.catalog.integration_events import ProductPriceUpdatedIntegrationEvent


class ProductPriceUpdatedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: ProductPriceUpdatedDomainEvent) -> None:
        await self._event_bus.publish(
            ProductPriceUpdatedIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                product_id=ev.product_id,
                sku=ev.sku,
                previous_unit_price=ev.previous_unit_price,
                new_unit_price=ev.new_unit_price,
                currency=ev.currency,
            )
        )
