from __future__ import annotations

from orbit.common.application import OrbitException
from orbit.modules.inventory.integration_events import OrderStockReservedIntegrationEvent
from orbit.modules.orders.application.orders.confirm_order_stock.handler import ConfirmOrderStockCommandHandler


class OrderStockReservedIntegrationEventHandler:
    def __init__(self, handler: ConfirmOrderStockCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: OrderStockReservedIntegrationEvent) -> None:
        res = await self._handler.handle(ev.order_id)
        if res.is_failure:
            raise OrbitException("ConfirmOrderStockCommand", res.error)
