from __future__ import annotations

from orbit.common.application import EventBus
from orbit.modules.orders.domain import OrderCancelledDomainEvent
from orbit.modules.orders.integration_events import OrderCancelledIntegrationEvent


class OrderCancelledDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: OrderCancelledDomainEvent) -> None:
        await self._event_bus.publish(
            OrderCancelledIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                order_id=ev.order_id,
                order_number=ev.order_number,
                reason=ev.reason,
            )
        )
