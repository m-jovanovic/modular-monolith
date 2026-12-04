from __future__ import annotations

from fastapi import APIRouter

from orbit.modules.inventory.application import InventoryApplication
from orbit.modules.inventory.presentation.movements import register_get_stock_movements_endpoint
from orbit.modules.inventory.presentation.purchase_orders.cancel import register_cancel_purchase_order
from orbit.modules.inventory.presentation.purchase_orders.create import register_create_purchase_order
from orbit.modules.inventory.presentation.purchase_orders.list_orders import register_list_purchase_orders
from orbit.modules.inventory.presentation.purchase_orders.receive import register_receive_purchase_order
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
    register_create_purchase_order(router, app_service)
    register_receive_purchase_order(router, app_service)
    register_cancel_purchase_order(router, app_service)
    register_list_purchase_orders(router, app_service)
    return router


__all__ = [
    "AdjustStockRequest",
    "RestockRequest",
    "create_inventory_router",
]
