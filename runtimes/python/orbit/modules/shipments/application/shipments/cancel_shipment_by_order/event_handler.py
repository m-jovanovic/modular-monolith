from __future__ import annotations

from orbit.common.application import OrbitException
from orbit.modules.orders.integration_events import OrderCancelledIntegrationEvent
from orbit.modules.shipments.application.shipments.cancel_shipment_by_order.handler import (
    CancelShipmentByOrderCommandHandler,
)


class OrderCancelledIntegrationEventHandler:
    def __init__(self, handler: CancelShipmentByOrderCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: OrderCancelledIntegrationEvent) -> None:
        res = await self._handler.handle(ev.order_id)
        if res.is_failure:
            raise OrbitException("CancelShipmentByOrderCommand", res.error)
