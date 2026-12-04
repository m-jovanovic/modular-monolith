from __future__ import annotations

from orbit.common.application import OrbitException
from orbit.modules.catalog.integration_events import ProductPublishedIntegrationEvent
from orbit.modules.inventory.application.stock.provision_stock_item.command import ProvisionStockItemCommand
from orbit.modules.inventory.application.stock.provision_stock_item.handler import (
    ProvisionStockItemCommandHandler,
)


class ProductPublishedIntegrationEventHandler:
    def __init__(self, handler: ProvisionStockItemCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: ProductPublishedIntegrationEvent) -> None:
        res = await self._handler.handle(
            ProvisionStockItemCommand(
                product_id=ev.product_id,
                sku=ev.sku,
                product_name=ev.name,
                initial_quantity=ev.initial_stock_quantity,
                reorder_threshold=ev.reorder_threshold,
            )
        )
        if res.is_failure:
            raise OrbitException("ProvisionStockItemCommand", res.error)
