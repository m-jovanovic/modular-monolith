from __future__ import annotations

from orbit.common.application import OrbitException
from orbit.modules.inventory.integration_events import OrderStockReservedIntegrationEvent
from orbit.modules.shipments.application.shipments.create_shipment_for_order.command import (
    CreateShipmentForOrderCommand,
)
from orbit.modules.shipments.application.shipments.create_shipment_for_order.handler import (
    CreateShipmentForOrderCommandHandler,
)
from orbit.modules.shipments.domain import ShipmentItemInput


class OrderStockReservedIntegrationEventHandler:
    def __init__(self, handler: CreateShipmentForOrderCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: OrderStockReservedIntegrationEvent) -> None:
        items = tuple(
            ShipmentItemInput(i.product_id, i.sku, i.product_name, i.quantity)
            for i in ev.reserved_items
        )
        res = await self._handler.handle(
            CreateShipmentForOrderCommand(
                customer_id=ev.customer_id,
                order_id=ev.order_id,
                order_number=ev.order_number,
                recipient_name=ev.recipient_name,
                shipping_street=ev.shipping_street,
                shipping_city=ev.shipping_city,
                shipping_country=ev.shipping_country,
                shipping_postal_code=ev.shipping_postal_code,
                items=items,
            )
        )
        if res.is_failure:
            raise OrbitException("CreateShipmentForOrderCommand", res.error)
