from __future__ import annotations

from datetime import datetime
from typing import Any
from uuid import UUID

from orbit.common.application import Clock, DbQueryExecutor, EventBus
from orbit.common.event_bus import TopicSubscriptionRegistry
from orbit.common.infrastructure import ModuleDatabase
from orbit.modules.catalog.integration_events import (
    ProductDiscontinuedIntegrationEvent,
    ProductPublishedIntegrationEvent,
)
from orbit.modules.inventory.application import (
    AdjustStockCommandHandler,
    CommitDispatchedStockCommandHandler,
    GetStockByProductQueryHandler,
    GetStockItemsQueryHandler,
    GetStockMovementsQueryHandler,
    InventoryApplication,
    LowStockDetectedDomainEventHandler,
    MarkStockDiscontinuedCommandHandler,
    OrderCancelledIntegrationEventHandler,
    OrderPlacedIntegrationEventHandler,
    OrderStockRejectedDomainEventHandler,
    OrderStockReservedDomainEventHandler,
    ProductDiscontinuedIntegrationEventHandler,
    ProductPublishedIntegrationEventHandler,
    ProvisionStockItemCommandHandler,
    ReleaseOrderStockCommandHandler,
    ReserveOrderStockCommandHandler,
    RestockItemCommandHandler,
    ShipmentDispatchedIntegrationEventHandler,
)
from orbit.modules.inventory.application.purchase_orders.cancel.handler import CancelPurchaseOrderHandler
from orbit.modules.inventory.application.purchase_orders.create.handler import CreatePurchaseOrderHandler
from orbit.modules.inventory.application.purchase_orders.list_orders.handler import ListPurchaseOrdersHandler
from orbit.modules.inventory.application.purchase_orders.receive.handler import ReceivePurchaseOrderHandler
from orbit.modules.inventory.domain import (
    LowStockDetectedDomainEvent,
    OrderStockRejectedDomainEvent,
    OrderStockReservedDomainEvent,
    ReservedLineSnapshot,
)
from orbit.modules.inventory.infrastructure.database import (
    INVENTORY_MIGRATION_DDL,
    INVENTORY_SCHEMA,
    apply_inventory_migrations,
)
from orbit.modules.inventory.infrastructure.inbox import INVENTORY_INBOX_SQL
from orbit.modules.inventory.infrastructure.outbox import INVENTORY_OUTBOX_SQL
from orbit.modules.inventory.infrastructure.purchase_orders.repository import PostgresPurchaseOrderRepository
from orbit.modules.inventory.infrastructure.stock import PostgresStockRepository
from orbit.modules.orders.integration_events import (
    OrderCancelledIntegrationEvent,
    OrderPlacedIntegrationEvent,
)
from orbit.modules.shipments.integration_events import ShipmentDispatchedIntegrationEvent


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
    repo = PostgresStockRepository(module_db)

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
        "Orbit.Modules.Inventory.Domain.Stock.OrderStockReservedDomainEvent",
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
        "Orbit.Modules.Inventory.Domain.Stock.OrderStockRejectedDomainEvent",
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
        "Orbit.Modules.Inventory.Domain.Stock.LowStockDetectedDomainEvent",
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
            "Orbit.Modules.Inventory.Application.ProductPublishedIntegrationEventHandler",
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
            "Orbit.Modules.Inventory.Application.ProductDiscontinuedIntegrationEventHandler",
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
            "Orbit.Modules.Inventory.Application.OrderPlacedIntegrationEventHandler",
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
            "Orbit.Modules.Inventory.Application.OrderCancelledIntegrationEventHandler",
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
            "Orbit.Modules.Inventory.Application.ShipmentDispatchedIntegrationEventHandler",
            lambda ev: {"id": str(ev.id), "orderId": str(ev.order_id), "shipmentNumber": ev.shipment_number},
            dispatched_ie_h.handle,
            subscription_name="inventory.shipment-dispatched",
        ),
    )

    orders = PostgresPurchaseOrderRepository(module_db)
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
    "INVENTORY_MIGRATION_DDL",
    "INVENTORY_SCHEMA",
    "PostgresStockRepository",
    "apply_inventory_migrations",
    "build_inventory_module",
]
