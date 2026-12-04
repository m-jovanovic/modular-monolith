from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from orbit.common.domain import Result
from orbit.modules.inventory.application.abstractions import InventoryUnitOfWork
from orbit.modules.inventory.application.movements import (
    GetStockMovementsQuery,
    GetStockMovementsQueryHandler,
    StockMovementResponse,
)
from orbit.modules.inventory.application.purchase_orders.create.command import CreatePurchaseOrder
from orbit.modules.inventory.application.purchase_orders.list_orders.response import PurchaseOrderResponse
from orbit.modules.inventory.application.purchase_orders.receive.command import ReceivePurchaseOrder
from orbit.modules.inventory.application.reservations import (
    CommitDispatchedStockCommand,
    CommitDispatchedStockCommandHandler,
    OrderCancelledIntegrationEventHandler,
    OrderPlacedIntegrationEventHandler,
    OrderStockRejectedDomainEventHandler,
    OrderStockReservedDomainEventHandler,
    ReleaseOrderStockCommand,
    ReleaseOrderStockCommandHandler,
    ReserveOrderStockCommand,
    ReserveOrderStockCommandHandler,
    ReserveOrderStockLine,
    ShipmentDispatchedIntegrationEventHandler,
)
from orbit.modules.inventory.application.stock import (
    AdjustStockCommand,
    AdjustStockCommandHandler,
    GetStockByProductQuery,
    GetStockByProductQueryHandler,
    GetStockItemsQuery,
    GetStockItemsQueryHandler,
    LowStockDetectedDomainEventHandler,
    MarkStockDiscontinuedCommand,
    MarkStockDiscontinuedCommandHandler,
    ProductDiscontinuedIntegrationEventHandler,
    ProductPublishedIntegrationEventHandler,
    ProvisionStockItemCommand,
    ProvisionStockItemCommandHandler,
    RestockItemCommand,
    RestockItemCommandHandler,
    StockItemResponse,
)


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


__all__ = [
    "AdjustStockCommand",
    "AdjustStockCommandHandler",
    "CommitDispatchedStockCommand",
    "CommitDispatchedStockCommandHandler",
    "GetStockByProductQuery",
    "GetStockByProductQueryHandler",
    "GetStockItemsQuery",
    "GetStockItemsQueryHandler",
    "GetStockMovementsQuery",
    "GetStockMovementsQueryHandler",
    "InventoryApplication",
    "InventoryUnitOfWork",
    "LowStockDetectedDomainEventHandler",
    "MarkStockDiscontinuedCommand",
    "MarkStockDiscontinuedCommandHandler",
    "OrderCancelledIntegrationEventHandler",
    "OrderPlacedIntegrationEventHandler",
    "OrderStockRejectedDomainEventHandler",
    "OrderStockReservedDomainEventHandler",
    "ProductDiscontinuedIntegrationEventHandler",
    "ProductPublishedIntegrationEventHandler",
    "ProvisionStockItemCommand",
    "ProvisionStockItemCommandHandler",
    "ReleaseOrderStockCommand",
    "ReleaseOrderStockCommandHandler",
    "ReserveOrderStockCommand",
    "ReserveOrderStockCommandHandler",
    "ReserveOrderStockLine",
    "RestockItemCommand",
    "RestockItemCommandHandler",
    "ShipmentDispatchedIntegrationEventHandler",
    "StockItemResponse",
    "StockMovementResponse",
]
