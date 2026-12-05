from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from orbit.common.domain import Result
from orbit.modules.inventory.features.adjust_stock import (
    AdjustStockCommand,
)
from orbit.modules.inventory.features.create_purchase_order import CreatePurchaseOrder
from orbit.modules.inventory.features.get_purchase_orders import PurchaseOrderResponse
from orbit.modules.inventory.features.get_stock_items import (
    StockItemResponse,
)
from orbit.modules.inventory.features.get_stock_movements import (
    StockMovementResponse,
)
from orbit.modules.inventory.features.receive_purchase_order import ReceivePurchaseOrder
from orbit.modules.inventory.features.restock_item import RestockItemCommand


@dataclass(frozen=True)
class InventoryApplication:
    create_purchase_order: Callable[[CreatePurchaseOrder], Awaitable[Result[UUID]]]
    receive_purchase_order: Callable[[ReceivePurchaseOrder], Awaitable[Result[None]]]
    cancel_purchase_order: Callable[[UUID], Awaitable[Result[None]]]
    list_purchase_orders: Callable[[], Awaitable[list[PurchaseOrderResponse]]]
    restock_item: Callable[[RestockItemCommand], Awaitable[Result[None]]]
    adjust_stock: Callable[[AdjustStockCommand], Awaitable[Result[None]]]
    get_stock_items: Callable[[bool], Awaitable[Result[list[StockItemResponse]]]]
    get_stock_by_product: Callable[[UUID], Awaitable[Result[StockItemResponse]]]
    get_stock_movements: Callable[[UUID | None, int], Awaitable[Result[list[StockMovementResponse]]]]
