from __future__ import annotations

from orbit.common.application import OrbitException
from orbit.modules.inventory.application.reservations.release_order_stock.command import ReleaseOrderStockCommand
from orbit.modules.inventory.application.reservations.release_order_stock.handler import (
    ReleaseOrderStockCommandHandler,
)
from orbit.modules.orders.integration_events import OrderCancelledIntegrationEvent


class OrderCancelledIntegrationEventHandler:
    def __init__(self, handler: ReleaseOrderStockCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: OrderCancelledIntegrationEvent) -> None:
        res = await self._handler.handle(
            ReleaseOrderStockCommand(order_id=ev.order_id, order_number=ev.order_number)
        )
        if res.is_failure:
            raise OrbitException("ReleaseOrderStockCommand", res.error)
