from __future__ import annotations

from datetime import datetime
from typing import Any
from uuid import UUID

from fastapi import APIRouter

from modular_monolith.common.application import Clock, DbQueryExecutor, EventBus
from modular_monolith.common.event_bus import TopicSubscriptionRegistry
from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.catalog.contracts import (
    ProductDiscontinuedIntegrationEvent,
    ProductPublishedIntegrationEvent,
)
from modular_monolith.modules.inventory.database.inbox_sql import INVENTORY_INBOX_SQL
from modular_monolith.modules.inventory.database.migrations import apply_inventory_migrations
from modular_monolith.modules.inventory.database.outbox_sql import INVENTORY_OUTBOX_SQL
from modular_monolith.modules.inventory.database.purchase_order_repository import PurchaseOrderRepository
from modular_monolith.modules.inventory.database.schema import INVENTORY_SCHEMA
from modular_monolith.modules.inventory.database.stock_repository import StockRepository
from modular_monolith.modules.inventory.domain import (
    LowStockDetectedDomainEvent,
    OrderStockRejectedDomainEvent,
    OrderStockReservedDomainEvent,
    ReservedLineSnapshot,
)
from modular_monolith.modules.inventory.features.adjust_stock import (
    AdjustStockCommandHandler,
    LowStockDetectedDomainEventHandler,
    register_adjust_stock_endpoint,
)
from modular_monolith.modules.inventory.features.application import InventoryApplication
from modular_monolith.modules.inventory.features.cancel_purchase_order import (
    CancelPurchaseOrderHandler,
    register_cancel_purchase_order,
)
from modular_monolith.modules.inventory.features.commit_dispatched_stock import (
    CommitDispatchedStockCommandHandler,
    ShipmentDispatchedIntegrationEventHandler,
)
from modular_monolith.modules.inventory.features.create_purchase_order import (
    CreatePurchaseOrderHandler,
    register_create_purchase_order,
)
from modular_monolith.modules.inventory.features.get_purchase_orders import (
    ListPurchaseOrdersHandler,
    register_list_purchase_orders,
)
from modular_monolith.modules.inventory.features.get_stock_by_product import (
    GetStockByProductQueryHandler,
    register_get_stock_by_product_endpoint,
)
from modular_monolith.modules.inventory.features.get_stock_items import (
    GetStockItemsQueryHandler,
    register_get_stock_items_endpoint,
)
from modular_monolith.modules.inventory.features.get_stock_movements import (
    GetStockMovementsQueryHandler,
    register_get_stock_movements_endpoint,
)
from modular_monolith.modules.inventory.features.mark_stock_discontinued import (
    MarkStockDiscontinuedCommandHandler,
    ProductDiscontinuedIntegrationEventHandler,
)
from modular_monolith.modules.inventory.features.provision_stock_item import (
    ProductPublishedIntegrationEventHandler,
    ProvisionStockItemCommandHandler,
)
from modular_monolith.modules.inventory.features.receive_purchase_order import (
    ReceivePurchaseOrderHandler,
    register_receive_purchase_order,
)
from modular_monolith.modules.inventory.features.release_order_stock import (
    OrderCancelledIntegrationEventHandler,
    ReleaseOrderStockCommandHandler,
)
from modular_monolith.modules.inventory.features.reserve_order_stock import (
    OrderPlacedIntegrationEventHandler,
    OrderStockRejectedDomainEventHandler,
    OrderStockReservedDomainEventHandler,
    ReserveOrderStockCommandHandler,
)
from modular_monolith.modules.inventory.features.restock_item import (
    RestockItemCommandHandler,
    register_restock_item_endpoint,
)
from modular_monolith.modules.orders.contracts import OrderCancelledIntegrationEvent, OrderPlacedIntegrationEvent
from modular_monolith.modules.shipments.contracts import ShipmentDispatchedIntegrationEvent


def create_inventory_router(app_service: InventoryApplication) -> APIRouter:
    router = APIRouter(tags=["Inventory"])
    register_get_stock_items_endpoint(router, app_service.get_stock_items)
    register_get_stock_by_product_endpoint(router, app_service.get_stock_by_product)
    register_restock_item_endpoint(router, app_service.restock_item)
    register_adjust_stock_endpoint(router, app_service.adjust_stock)
    register_get_stock_movements_endpoint(router, app_service.get_stock_movements)
    register_create_purchase_order(router, app_service.create_purchase_order)
    register_receive_purchase_order(router, app_service.receive_purchase_order)
    register_cancel_purchase_order(router, app_service.cancel_purchase_order)
    register_list_purchase_orders(router, app_service.list_purchase_orders)
    return router


def build_inventory_module(
    pool: Any,
    query_executor: DbQueryExecutor,
    event_bus: EventBus,
    registry: TopicSubscriptionRegistry,
    clock: Clock,
) -> tuple[InventoryApplication, ModuleDatabase]:
    module_db = ModuleDatabase(
        pool=pool,
        module_name="Inventory",
        schema_name=INVENTORY_SCHEMA,
        db_context_name="InventoryDbContext",
        outbox_sql=INVENTORY_OUTBOX_SQL,
        inbox_sql=INVENTORY_INBOX_SQL,
    )
    repo = StockRepository(module_db)

    provision_h = ProvisionStockItemCommandHandler(repo, clock, module_db)
    restock_h = RestockItemCommandHandler(repo, clock, module_db)
    adjust_h = AdjustStockCommandHandler(repo, clock, module_db)
    reserve_h = ReserveOrderStockCommandHandler(repo, clock, module_db)
    release_h = ReleaseOrderStockCommandHandler(repo, clock, module_db)
    commit_h = CommitDispatchedStockCommandHandler(repo, clock, module_db)
    discontinue_h = MarkStockDiscontinuedCommandHandler(repo, clock, module_db)

    get_items_q = GetStockItemsQueryHandler(query_executor)
    get_by_prod_q = GetStockByProductQueryHandler(query_executor)
    get_movements_q = GetStockMovementsQueryHandler(query_executor)

    reserved_ev_h = OrderStockReservedDomainEventHandler(event_bus)
    rejected_ev_h = OrderStockRejectedDomainEventHandler(event_bus)
    low_stock_ev_h = LowStockDetectedDomainEventHandler(event_bus)

    module_db.register_domain_event(
        OrderStockReservedDomainEvent,
        "ModularMonolith.Modules.Inventory.Domain.Stock.OrderStockReservedDomainEvent",
        serialize=lambda ev: {
            "id": str(ev.id),
            "occurredOnUtc": ev.occurred_on_utc.isoformat(),
            "orderId": str(ev.order_id),
            "orderNumber": ev.order_number,
            "customerId": str(ev.customer_id) if ev.customer_id else None,
            "recipientName": ev.recipient_name,
            "shippingStreet": ev.shipping_street,
            "shippingCity": ev.shipping_city,
            "shippingCountry": ev.shipping_country,
            "shippingPostalCode": ev.shipping_postal_code,
            "reservedItems": [
                {
                    "productId": str(i.product_id),
                    "sku": i.sku,
                    "productName": i.product_name,
                    "quantity": i.quantity,
                }
                for i in ev.reserved_items
            ],
        },
        deserialize=lambda d: OrderStockReservedDomainEvent(
            customer_id=UUID(d["customerId"]) if d.get("customerId") else None,
            id=UUID(d["id"]),
            occurred_on_utc=datetime.fromisoformat(d["occurredOnUtc"]),
            order_id=UUID(d["orderId"]),
            order_number=str(d["orderNumber"]),
            recipient_name=str(d["recipientName"]),
            shipping_street=str(d["shippingStreet"]),
            shipping_city=str(d["shippingCity"]),
            shipping_country=str(d["shippingCountry"]),
            shipping_postal_code=str(d["shippingPostalCode"]),
            reserved_items=tuple(
                ReservedLineSnapshot(
                    product_id=UUID(i["productId"]),
                    sku=str(i["sku"]),
                    product_name=str(i["productName"]),
                    quantity=int(i["quantity"]),
                )
                for i in d["reservedItems"]
            ),
        ),
        handlers=[("OrderStockReservedDomainEventHandler", reserved_ev_h.handle)],
    )
    module_db.register_domain_event(
        OrderStockRejectedDomainEvent,
        "ModularMonolith.Modules.Inventory.Domain.Stock.OrderStockRejectedDomainEvent",
        serialize=lambda ev: {
            "id": str(ev.id),
            "occurredOnUtc": ev.occurred_on_utc.isoformat(),
            "orderId": str(ev.order_id),
            "orderNumber": ev.order_number,
            "reason": ev.reason,
        },
        deserialize=lambda d: OrderStockRejectedDomainEvent(
            id=UUID(d["id"]),
            occurred_on_utc=datetime.fromisoformat(d["occurredOnUtc"]),
            order_id=UUID(d["orderId"]),
            order_number=str(d["orderNumber"]),
            reason=str(d["reason"]),
        ),
        handlers=[("OrderStockRejectedDomainEventHandler", rejected_ev_h.handle)],
    )
    module_db.register_domain_event(
        LowStockDetectedDomainEvent,
        "ModularMonolith.Modules.Inventory.Domain.Stock.LowStockDetectedDomainEvent",
        serialize=lambda ev: {
            "id": str(ev.id),
            "occurredOnUtc": ev.occurred_on_utc.isoformat(),
            "productId": str(ev.product_id),
            "sku": ev.sku,
            "productName": ev.product_name,
            "availableQuantity": ev.available_quantity,
            "reorderThreshold": ev.reorder_threshold,
        },
        deserialize=lambda d: LowStockDetectedDomainEvent(
            id=UUID(d["id"]),
            occurred_on_utc=datetime.fromisoformat(d["occurredOnUtc"]),
            product_id=UUID(d["productId"]),
            sku=str(d["sku"]),
            product_name=str(d["productName"]),
            available_quantity=int(d["availableQuantity"]),
            reorder_threshold=int(d["reorderThreshold"]),
        ),
        handlers=[("LowStockDetectedDomainEventHandler", low_stock_ev_h.handle)],
    )

    pub_ie_h = ProductPublishedIntegrationEventHandler(provision_h)
    disc_ie_h = ProductDiscontinuedIntegrationEventHandler(discontinue_h)
    placed_ie_h = OrderPlacedIntegrationEventHandler(reserve_h)
    cancelled_ie_h = OrderCancelledIntegrationEventHandler(release_h)
    dispatched_ie_h = ShipmentDispatchedIntegrationEventHandler(commit_h)

    registry.subscribe(
        ProductPublishedIntegrationEvent,
        "inventory.product-published",
        "ProductPublishedIntegrationEventHandler",
        module_db.wrap_inbox_handler(
            "ModularMonolith.Modules.Inventory.Application.ProductPublishedIntegrationEventHandler",
            lambda ev: {"id": str(ev.id), "productId": str(ev.product_id), "sku": ev.sku},
            pub_ie_h.handle,
            subscription_name="inventory.product-published",
        ),
    )
    registry.subscribe(
        ProductDiscontinuedIntegrationEvent,
        "inventory.product-discontinued",
        "ProductDiscontinuedIntegrationEventHandler",
        module_db.wrap_inbox_handler(
            "ModularMonolith.Modules.Inventory.Application.ProductDiscontinuedIntegrationEventHandler",
            lambda ev: {"id": str(ev.id), "productId": str(ev.product_id), "sku": ev.sku},
            disc_ie_h.handle,
            subscription_name="inventory.product-discontinued",
        ),
    )
    registry.subscribe(
        OrderPlacedIntegrationEvent,
        "inventory.order-placed",
        "OrderPlacedIntegrationEventHandler",
        module_db.wrap_inbox_handler(
            "ModularMonolith.Modules.Inventory.Application.OrderPlacedIntegrationEventHandler",
            lambda ev: {"id": str(ev.id), "orderId": str(ev.order_id), "orderNumber": ev.order_number},
            placed_ie_h.handle,
            subscription_name="inventory.order-placed",
        ),
    )
    registry.subscribe(
        OrderCancelledIntegrationEvent,
        "inventory.order-cancelled",
        "OrderCancelledIntegrationEventHandler",
        module_db.wrap_inbox_handler(
            "ModularMonolith.Modules.Inventory.Application.OrderCancelledIntegrationEventHandler",
            lambda ev: {"id": str(ev.id), "orderId": str(ev.order_id), "orderNumber": ev.order_number},
            cancelled_ie_h.handle,
            subscription_name="inventory.order-cancelled",
        ),
    )
    registry.subscribe(
        ShipmentDispatchedIntegrationEvent,
        "inventory.shipment-dispatched",
        "ShipmentDispatchedIntegrationEventHandler",
        module_db.wrap_inbox_handler(
            "ModularMonolith.Modules.Inventory.Application.ShipmentDispatchedIntegrationEventHandler",
            lambda ev: {"id": str(ev.id), "orderId": str(ev.order_id), "shipmentNumber": ev.shipment_number},
            dispatched_ie_h.handle,
            subscription_name="inventory.shipment-dispatched",
        ),
    )

    orders = PurchaseOrderRepository(module_db)
    inventory_app = InventoryApplication(
        create_purchase_order=module_db.wrap_command(CreatePurchaseOrderHandler(orders, repo, clock).handle),
        receive_purchase_order=module_db.wrap_command(
            ReceivePurchaseOrderHandler(orders, repo, clock, module_db).handle
        ),
        cancel_purchase_order=module_db.wrap_command(CancelPurchaseOrderHandler(orders, clock).handle),
        list_purchase_orders=ListPurchaseOrdersHandler(query_executor).handle,
        restock_item=module_db.wrap_command(restock_h.handle),
        adjust_stock=module_db.wrap_command(adjust_h.handle),
        get_stock_items=get_items_q.handle,
        get_stock_by_product=get_by_prod_q.handle,
        get_stock_movements=get_movements_q.handle,
    )
    return inventory_app, module_db


__all__ = [
    "apply_inventory_migrations",
    "build_inventory_module",
    "create_inventory_router",
]
