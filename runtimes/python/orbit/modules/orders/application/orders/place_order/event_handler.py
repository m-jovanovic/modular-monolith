from __future__ import annotations

from orbit.common.application import EventBus
from orbit.modules.orders.domain import OrderPlacedDomainEvent
from orbit.modules.orders.integration_events import OrderLineItemContract, OrderPlacedIntegrationEvent


class OrderPlacedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: OrderPlacedDomainEvent) -> None:
        items = tuple(
            OrderLineItemContract(i.product_id, i.sku, i.product_name, i.quantity, i.unit_price)
            for i in ev.items
        )
        await self._event_bus.publish(
            OrderPlacedIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                order_id=ev.order_id,
                order_number=ev.order_number,
                customer_id=ev.customer_id,
                customer_name=ev.customer_name,
                customer_email=ev.customer_email,
                shipping_street=ev.shipping_street,
                shipping_city=ev.shipping_city,
                shipping_country=ev.shipping_country,
                shipping_postal_code=ev.shipping_postal_code,
                items=items,
            )
        )
