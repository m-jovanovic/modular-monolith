from __future__ import annotations

from orbit.modules.inventory.application.stock.mark_stock_discontinued.command import MarkStockDiscontinuedCommand
from orbit.modules.inventory.application.stock.mark_stock_discontinued.event_handler import (
    ProductDiscontinuedIntegrationEventHandler,
)
from orbit.modules.inventory.application.stock.mark_stock_discontinued.handler import (
    MarkStockDiscontinuedCommandHandler,
)

__all__ = [
    "MarkStockDiscontinuedCommand",
    "MarkStockDiscontinuedCommandHandler",
    "ProductDiscontinuedIntegrationEventHandler",
]
