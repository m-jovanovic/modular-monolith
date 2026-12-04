from __future__ import annotations

from orbit.modules.inventory.application.stock.adjust_stock import (
    AdjustStockCommand,
    AdjustStockCommandHandler,
    LowStockDetectedDomainEventHandler,
)
from orbit.modules.inventory.application.stock.get_stock_by_product import (
    GetStockByProductQuery,
    GetStockByProductQueryHandler,
)
from orbit.modules.inventory.application.stock.get_stock_items import (
    GetStockItemsQuery,
    GetStockItemsQueryHandler,
    StockItemResponse,
)
from orbit.modules.inventory.application.stock.mark_stock_discontinued import (
    MarkStockDiscontinuedCommand,
    MarkStockDiscontinuedCommandHandler,
    ProductDiscontinuedIntegrationEventHandler,
)
from orbit.modules.inventory.application.stock.provision_stock_item import (
    ProductPublishedIntegrationEventHandler,
    ProvisionStockItemCommand,
    ProvisionStockItemCommandHandler,
)
from orbit.modules.inventory.application.stock.restock_item import (
    RestockItemCommand,
    RestockItemCommandHandler,
)

__all__ = [
    "AdjustStockCommand",
    "AdjustStockCommandHandler",
    "GetStockByProductQuery",
    "GetStockByProductQueryHandler",
    "GetStockItemsQuery",
    "GetStockItemsQueryHandler",
    "LowStockDetectedDomainEventHandler",
    "MarkStockDiscontinuedCommand",
    "MarkStockDiscontinuedCommandHandler",
    "ProductDiscontinuedIntegrationEventHandler",
    "ProductPublishedIntegrationEventHandler",
    "ProvisionStockItemCommand",
    "ProvisionStockItemCommandHandler",
    "RestockItemCommand",
    "RestockItemCommandHandler",
    "StockItemResponse",
]
