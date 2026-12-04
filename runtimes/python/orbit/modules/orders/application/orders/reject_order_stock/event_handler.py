from __future__ import annotations

from orbit.common.application import OrbitException
from orbit.modules.inventory.integration_events import OrderStockRejectedIntegrationEvent
from orbit.modules.orders.application.orders.reject_order_stock.handler import RejectOrderStockCommandHandler


class OrderStockRejectedIntegrationEventHandler:
    def __init__(self, handler: RejectOrderStockCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: OrderStockRejectedIntegrationEvent) -> None:
        res = await self._handler.handle(ev.order_id, ev.reason)
        if res.is_failure:
            raise OrbitException("RejectOrderStockCommand", res.error)
