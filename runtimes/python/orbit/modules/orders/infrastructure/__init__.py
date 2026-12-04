from __future__ import annotations

from datetime import datetime
from decimal import Decimal
from typing import Any
from uuid import UUID

from orbit.common.application import Clock, DbQueryExecutor, EventBus
from orbit.common.event_bus import TopicSubscriptionRegistry
from orbit.common.infrastructure import ModuleDatabase
from orbit.modules.catalog.public_api import CatalogPublicApi
from orbit.modules.inventory.integration_events import (
    OrderStockRejectedIntegrationEvent,
    OrderStockReservedIntegrationEvent,
)
from orbit.modules.orders.application import (
    CancelOrderCommandHandler,
    ConfirmOrderStockCommandHandler,
    GetOrderByIdQueryHandler,
    GetOrdersOverviewQueryHandler,
    GetOrdersQueryHandler,
    MarkOrderDeliveredCommandHandler,
    MarkOrderShippedCommandHandler,
    OrderCancelledDomainEventHandler,
    OrderPlacedDomainEventHandler,
    OrdersApplication,
    OrderStockRejectedIntegrationEventHandler,
    OrderStockReservedIntegrationEventHandler,
    PlaceOrderCommandHandler,
    RejectOrderStockCommandHandler,
    ShipmentDeliveredIntegrationEventHandler,
    ShipmentDispatchedIntegrationEventHandler,
    UpsertCustomerCommandHandler,
    UserProfileUpdatedIntegrationEventHandler,
    UserRegisteredIntegrationEventHandler,
)
from orbit.modules.orders.domain import (
    OrderCancelledDomainEvent,
    OrderLineSnapshot,
    OrderPlacedDomainEvent,
)
from orbit.modules.orders.infrastructure.customers import PostgresCustomerRepository
from orbit.modules.orders.infrastructure.database import (
    ORDERS_MIGRATION_DDL,
    ORDERS_SCHEMA,
    apply_orders_migrations,
)
from orbit.modules.orders.infrastructure.inbox import ORDERS_INBOX_SQL
from orbit.modules.orders.infrastructure.orders import PostgresOrderRepository
from orbit.modules.orders.infrastructure.outbox import ORDERS_OUTBOX_SQL
from orbit.modules.shipments.integration_events import (
    ShipmentDeliveredIntegrationEvent,
    ShipmentDispatchedIntegrationEvent,
)
from orbit.modules.users.integration_events import (
    UserProfileUpdatedIntegrationEvent,
    UserRegisteredIntegrationEvent,
)


def build_orders_module(
    pool: Any,
    query_executor: DbQueryExecutor,
    catalog_public_api: CatalogPublicApi,
    event_bus: EventBus,
    registry: TopicSubscriptionRegistry,
    clock: Clock,
) -> tuple[OrdersApplication, ModuleDatabase]:
    module_db = ModuleDatabase(
        pool=pool,
        module_name="Orders",
        schema_name=ORDERS_SCHEMA,
        db_context_name="OrdersDbContext",
        outbox_sql=ORDERS_OUTBOX_SQL,
        inbox_sql=ORDERS_INBOX_SQL,
    )
    cust_repo = PostgresCustomerRepository(module_db)
    order_repo = PostgresOrderRepository(module_db)

    upsert_cust_h = UpsertCustomerCommandHandler(cust_repo, clock, module_db)
    place_order_h = PlaceOrderCommandHandler(cust_repo, order_repo, catalog_public_api, clock, module_db)
    cancel_order_h = CancelOrderCommandHandler(order_repo, clock, module_db)
    confirm_stock_h = ConfirmOrderStockCommandHandler(order_repo, clock, module_db)
    reject_stock_h = RejectOrderStockCommandHandler(order_repo, clock, module_db)
    mark_shipped_h = MarkOrderShippedCommandHandler(order_repo, clock, module_db)
    mark_delivered_h = MarkOrderDeliveredCommandHandler(order_repo, clock, module_db)

    get_by_id_q = GetOrderByIdQueryHandler(query_executor)
    get_orders_q = GetOrdersQueryHandler(query_executor)
    get_overview_q = GetOrdersOverviewQueryHandler(query_executor)

    placed_ev_h = OrderPlacedDomainEventHandler(event_bus)
    cancelled_ev_h = OrderCancelledDomainEventHandler(event_bus)

    module_db.register_domain_event(
        OrderPlacedDomainEvent,
        "Orbit.Modules.Orders.Domain.Orders.OrderPlacedDomainEvent",
        serialize=lambda ev: {
            "id": str(ev.id),
            "occurredOnUtc": ev.occurred_on_utc.isoformat(),
            "orderId": str(ev.order_id),
            "orderNumber": ev.order_number,
            "customerId": str(ev.customer_id),
            "customerName": ev.customer_name,
            "customerEmail": ev.customer_email,
            "shippingStreet": ev.shipping_street,
            "shippingCity": ev.shipping_city,
            "shippingCountry": ev.shipping_country,
            "shippingPostalCode": ev.shipping_postal_code,
            "items": [
                {
                    "productId": str(i.product_id),
                    "sku": i.sku,
                    "productName": i.product_name,
                    "quantity": i.quantity,
                    "unitPrice": str(i.unit_price),
                }
                for i in ev.items
            ],
        },
        deserialize=lambda d: OrderPlacedDomainEvent(
            id=UUID(d["id"]),
            occurred_on_utc=datetime.fromisoformat(d["occurredOnUtc"]),
            order_id=UUID(d["orderId"]),
            order_number=str(d["orderNumber"]),
            customer_id=UUID(d["customerId"]),
            customer_name=str(d["customerName"]),
            customer_email=str(d["customerEmail"]),
            shipping_street=str(d["shippingStreet"]),
            shipping_city=str(d["shippingCity"]),
            shipping_country=str(d["shippingCountry"]),
            shipping_postal_code=str(d["shippingPostalCode"]),
            items=tuple(
                OrderLineSnapshot(
                    product_id=UUID(i["productId"]),
                    sku=str(i["sku"]),
                    product_name=str(i["productName"]),
                    quantity=int(i["quantity"]),
                    unit_price=Decimal(str(i["unitPrice"])),
                )
                for i in d["items"]
            ),
        ),
        handlers=[("OrderPlacedDomainEventHandler", placed_ev_h.handle)],
    )
    module_db.register_domain_event(
        OrderCancelledDomainEvent,
        "Orbit.Modules.Orders.Domain.Orders.OrderCancelledDomainEvent",
        serialize=lambda ev: {
            "id": str(ev.id),
            "occurredOnUtc": ev.occurred_on_utc.isoformat(),
            "orderId": str(ev.order_id),
            "orderNumber": ev.order_number,
            "reason": ev.reason,
        },
        deserialize=lambda d: OrderCancelledDomainEvent(
            id=UUID(d["id"]),
            occurred_on_utc=datetime.fromisoformat(d["occurredOnUtc"]),
            order_id=UUID(d["orderId"]),
            order_number=str(d["orderNumber"]),
            reason=str(d["reason"]),
        ),
        handlers=[("OrderCancelledDomainEventHandler", cancelled_ev_h.handle)],
    )

    user_reg_ie_h = UserRegisteredIntegrationEventHandler(upsert_cust_h)
    user_prof_ie_h = UserProfileUpdatedIntegrationEventHandler(cust_repo, module_db)
    stock_res_ie_h = OrderStockReservedIntegrationEventHandler(confirm_stock_h)
    stock_rej_ie_h = OrderStockRejectedIntegrationEventHandler(reject_stock_h)
    ship_disp_ie_h = ShipmentDispatchedIntegrationEventHandler(mark_shipped_h)
    ship_deliv_ie_h = ShipmentDeliveredIntegrationEventHandler(mark_delivered_h)

    registry.subscribe(
        UserRegisteredIntegrationEvent,
        "orders.user-registered",
        "UserRegisteredIntegrationEventHandler",
        module_db.wrap_inbox_handler(
            "Orbit.Modules.Orders.Application.UserRegisteredIntegrationEventHandler",
            lambda ev: {"id": str(ev.id), "userId": str(ev.user_id), "email": ev.email},
            user_reg_ie_h.handle,
            subscription_name="orders.user-registered",
        ),
    )
    registry.subscribe(
        UserProfileUpdatedIntegrationEvent,
        "orders.user-profile-updated",
        "UserProfileUpdatedIntegrationEventHandler",
        module_db.wrap_inbox_handler(
            "Orbit.Modules.Orders.Application.UserProfileUpdatedIntegrationEventHandler",
            lambda ev: {"id": str(ev.id), "userId": str(ev.user_id), "firstName": ev.first_name},
            user_prof_ie_h.handle,
            subscription_name="orders.user-profile-updated",
        ),
    )
    registry.subscribe(
        OrderStockReservedIntegrationEvent,
        "orders.order-stock-reserved",
        "OrderStockReservedIntegrationEventHandler",
        module_db.wrap_inbox_handler(
            "Orbit.Modules.Orders.Application.OrderStockReservedIntegrationEventHandler",
            lambda ev: {"id": str(ev.id), "orderId": str(ev.order_id)},
            stock_res_ie_h.handle,
            subscription_name="orders.order-stock-reserved",
        ),
    )
    registry.subscribe(
        OrderStockRejectedIntegrationEvent,
        "orders.order-stock-rejected",
        "OrderStockRejectedIntegrationEventHandler",
        module_db.wrap_inbox_handler(
            "Orbit.Modules.Orders.Application.OrderStockRejectedIntegrationEventHandler",
            lambda ev: {"id": str(ev.id), "orderId": str(ev.order_id), "reason": ev.reason},
            stock_rej_ie_h.handle,
            subscription_name="orders.order-stock-rejected",
        ),
    )
    registry.subscribe(
        ShipmentDispatchedIntegrationEvent,
        "orders.shipment-dispatched",
        "ShipmentDispatchedIntegrationEventHandler",
        module_db.wrap_inbox_handler(
            "Orbit.Modules.Orders.Application.ShipmentDispatchedIntegrationEventHandler",
            lambda ev: {"id": str(ev.id), "orderId": str(ev.order_id), "trackingCode": ev.tracking_code},
            ship_disp_ie_h.handle,
            subscription_name="orders.shipment-dispatched",
        ),
    )
    registry.subscribe(
        ShipmentDeliveredIntegrationEvent,
        "orders.shipment-delivered",
        "ShipmentDeliveredIntegrationEventHandler",
        module_db.wrap_inbox_handler(
            "Orbit.Modules.Orders.Application.ShipmentDeliveredIntegrationEventHandler",
            lambda ev: {"id": str(ev.id), "orderId": str(ev.order_id)},
            ship_deliv_ie_h.handle,
            subscription_name="orders.shipment-delivered",
        ),
    )

    orders_app = OrdersApplication(
        place_order=module_db.wrap_command(place_order_h.handle),
        cancel_order=module_db.wrap_command(cancel_order_h.handle),
        get_order_by_id=get_by_id_q.handle,
        get_orders=get_orders_q.handle,
        get_overview=get_overview_q.handle,
    )
    return orders_app, module_db


__all__ = [
    "ORDERS_MIGRATION_DDL",
    "ORDERS_SCHEMA",
    "PostgresCustomerRepository",
    "PostgresOrderRepository",
    "apply_orders_migrations",
    "build_orders_module",
]
