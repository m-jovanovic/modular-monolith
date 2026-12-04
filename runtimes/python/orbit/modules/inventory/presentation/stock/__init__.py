from __future__ import annotations

from orbit.modules.inventory.presentation.stock.adjust_stock import (
    AdjustStockRequest,
    register_adjust_stock_endpoint,
)
from orbit.modules.inventory.presentation.stock.get_stock_by_product import register_get_stock_by_product_endpoint
from orbit.modules.inventory.presentation.stock.get_stock_items import register_get_stock_items_endpoint
from orbit.modules.inventory.presentation.stock.restock_item import (
    RestockRequest,
    register_restock_item_endpoint,
)
from orbit.modules.inventory.presentation.stock.serializer import serialize_stock

__all__ = [
    "AdjustStockRequest",
    "RestockRequest",
    "register_adjust_stock_endpoint",
    "register_get_stock_by_product_endpoint",
    "register_get_stock_items_endpoint",
    "register_restock_item_endpoint",
    "serialize_stock",
]
