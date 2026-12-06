from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from modular_monolith.common.domain import Result
from modular_monolith.modules.inventory.features.adjust_stock import (
    AdjustStockCommand,
)
from modular_monolith.modules.inventory.features.create_purchase_order import CreatePurchaseOrder
from modular_monolith.modules.inventory.features.get_purchase_orders import PurchaseOrderResponse
from modular_monolith.modules.inventory.features.get_stock_items import (
    StockItemResponse,
)
from modular_monolith.modules.inventory.features.get_stock_movements import (
    StockMovementResponse,
)
from modular_monolith.modules.inventory.features.receive_purchase_order import ReceivePurchaseOrder
from modular_monolith.modules.inventory.features.restock_item import RestockItemCommand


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
