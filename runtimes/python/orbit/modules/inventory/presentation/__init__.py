from __future__ import annotations

from fastapi import APIRouter

from orbit.modules.inventory.application import InventoryApplication
from orbit.modules.inventory.presentation.movements import register_get_stock_movements_endpoint
from orbit.modules.inventory.presentation.stock import (
    AdjustStockRequest,
    RestockRequest,
    register_adjust_stock_endpoint,
    register_get_stock_by_product_endpoint,
    register_get_stock_items_endpoint,
    register_restock_item_endpoint,
)


def create_inventory_router(app_service: InventoryApplication) -> APIRouter:
    router = APIRouter(tags=["Inventory"])
    register_get_stock_items_endpoint(router, app_service)
    register_get_stock_by_product_endpoint(router, app_service)
    register_restock_item_endpoint(router, app_service)
    register_adjust_stock_endpoint(router, app_service)
    register_get_stock_movements_endpoint(router, app_service)
    return router


__all__ = [
    "AdjustStockRequest",
    "RestockRequest",
    "create_inventory_router",
]
