from __future__ import annotations

from orbit.common.application import OrbitException
from orbit.modules.catalog.integration_events import ProductDiscontinuedIntegrationEvent
from orbit.modules.inventory.application.stock.mark_stock_discontinued.command import MarkStockDiscontinuedCommand
from orbit.modules.inventory.application.stock.mark_stock_discontinued.handler import (
    MarkStockDiscontinuedCommandHandler,
)


class ProductDiscontinuedIntegrationEventHandler:
    def __init__(self, handler: MarkStockDiscontinuedCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: ProductDiscontinuedIntegrationEvent) -> None:
        res = await self._handler.handle(MarkStockDiscontinuedCommand(product_id=ev.product_id))
        if res.is_failure:
            raise OrbitException("MarkStockDiscontinuedCommand", res.error)
