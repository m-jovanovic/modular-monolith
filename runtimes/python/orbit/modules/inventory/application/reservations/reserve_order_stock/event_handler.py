from __future__ import annotations

from orbit.common.application import EventBus, OrbitException
from orbit.modules.inventory.application.reservations.reserve_order_stock.command import (
    ReserveOrderStockCommand,
    ReserveOrderStockLine,
)
from orbit.modules.inventory.application.reservations.reserve_order_stock.handler import (
    ReserveOrderStockCommandHandler,
)
from orbit.modules.inventory.domain import OrderStockRejectedDomainEvent, OrderStockReservedDomainEvent
from orbit.modules.inventory.integration_events import (
    OrderStockRejectedIntegrationEvent,
    OrderStockReservedIntegrationEvent,
    ReservedOrderLineContract,
)
from orbit.modules.orders.integration_events import OrderPlacedIntegrationEvent


class OrderStockReservedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: OrderStockReservedDomainEvent) -> None:
        lines = tuple(
            ReservedOrderLineContract(i.product_id, i.sku, i.product_name, i.quantity)
            for i in ev.reserved_items
        )
        await self._event_bus.publish(
            OrderStockReservedIntegrationEvent(
                customer_id=ev.customer_id,
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                order_id=ev.order_id,
                order_number=ev.order_number,
                recipient_name=ev.recipient_name,
                shipping_street=ev.shipping_street,
                shipping_city=ev.shipping_city,
                shipping_country=ev.shipping_country,
                shipping_postal_code=ev.shipping_postal_code,
                reserved_items=lines,
            )
        )


class OrderStockRejectedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: OrderStockRejectedDomainEvent) -> None:
        await self._event_bus.publish(
            OrderStockRejectedIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                order_id=ev.order_id,
                order_number=ev.order_number,
                reason=ev.reason,
            )
        )


class OrderPlacedIntegrationEventHandler:
    def __init__(self, handler: ReserveOrderStockCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: OrderPlacedIntegrationEvent) -> None:
        lines = tuple(
            ReserveOrderStockLine(i.product_id, i.sku, i.product_name, i.quantity)
            for i in ev.items
        )
        res = await self._handler.handle(
            ReserveOrderStockCommand(
                customer_id=ev.customer_id,
                order_id=ev.order_id,
                order_number=ev.order_number,
                recipient_name=ev.customer_name,
                shipping_street=ev.shipping_street,
                shipping_city=ev.shipping_city,
                shipping_country=ev.shipping_country,
                shipping_postal_code=ev.shipping_postal_code,
                lines=lines,
            )
        )
        if res.is_failure:
            raise OrbitException("ReserveOrderStockCommand", res.error)
