from __future__ import annotations

from datetime import datetime
from decimal import Decimal
from typing import Any
from uuid import UUID

from fastapi import APIRouter

from modular_monolith.common.application import Clock, DbQueryExecutor, EventBus
from modular_monolith.common.event_bus import TopicSubscriptionRegistry
from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.catalog.contracts import CatalogPublicApi
from modular_monolith.modules.inventory.contracts import (
    OrderStockRejectedIntegrationEvent,
    OrderStockReservedIntegrationEvent,
)
from modular_monolith.modules.orders.database.customer_repository import CustomerRepository
from modular_monolith.modules.orders.database.inbox_sql import ORDERS_INBOX_SQL
from modular_monolith.modules.orders.database.migrations import apply_orders_migrations
from modular_monolith.modules.orders.database.order_repository import OrderRepository
from modular_monolith.modules.orders.database.outbox_sql import ORDERS_OUTBOX_SQL
from modular_monolith.modules.orders.database.schema import ORDERS_SCHEMA
from modular_monolith.modules.orders.domain import OrderCancelledDomainEvent, OrderLineSnapshot, OrderPlacedDomainEvent
from modular_monolith.modules.orders.features.application import OrdersApplication
from modular_monolith.modules.orders.features.cancel_order import (
    CancelOrderCommandHandler,
    OrderCancelledDomainEventHandler,
    register_cancel_order_endpoint,
)
from modular_monolith.modules.orders.features.confirm_order_stock import (
    ConfirmOrderStockCommandHandler,
    OrderStockReservedIntegrationEventHandler,
)
from modular_monolith.modules.orders.features.get_order_by_id import (
    GetOrderByIdQueryHandler,
    register_get_order_by_id_endpoint,
)
from modular_monolith.modules.orders.features.get_orders import GetOrdersQueryHandler, register_get_orders_endpoint
from modular_monolith.modules.orders.features.get_orders_overview import (
    GetOrdersOverviewQueryHandler,
    register_get_orders_overview_endpoint,
)
from modular_monolith.modules.orders.features.mark_order_delivered import (
    MarkOrderDeliveredCommandHandler,
    ShipmentDeliveredIntegrationEventHandler,
)
from modular_monolith.modules.orders.features.mark_order_shipped import (
    MarkOrderShippedCommandHandler,
    ShipmentDispatchedIntegrationEventHandler,
)
from modular_monolith.modules.orders.features.place_order import (
    OrderPlacedDomainEventHandler,
    PlaceOrderCommandHandler,
    register_place_order_endpoint,
)
from modular_monolith.modules.orders.features.reject_order_stock import (
    OrderStockRejectedIntegrationEventHandler,
    RejectOrderStockCommandHandler,
)
from modular_monolith.modules.orders.features.update_customer_profile import UserProfileUpdatedIntegrationEventHandler
from modular_monolith.modules.orders.features.upsert_customer import (
    UpsertCustomerCommandHandler,
    UserRegisteredIntegrationEventHandler,
)
from modular_monolith.modules.shipments.contracts import (
    ShipmentDeliveredIntegrationEvent,
    ShipmentDispatchedIntegrationEvent,
)
from modular_monolith.modules.users.contracts import UserProfileUpdatedIntegrationEvent, UserRegisteredIntegrationEvent


def create_orders_router(app_service: OrdersApplication) -> APIRouter:
    router = APIRouter(tags=["Orders"])
    register_place_order_endpoint(router, app_service.place_order)
    register_get_orders_endpoint(router, app_service.get_orders)
    register_get_orders_overview_endpoint(router, app_service.get_overview)
    register_get_order_by_id_endpoint(router, app_service.get_order_by_id)
    register_cancel_order_endpoint(router, app_service.cancel_order)
    return router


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
    cust_repo = CustomerRepository(module_db)
    order_repo = OrderRepository(module_db)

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
        "ModularMonolith.Modules.Orders.Domain.Orders.OrderPlacedDomainEvent",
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
        "ModularMonolith.Modules.Orders.Domain.Orders.OrderCancelledDomainEvent",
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
            "ModularMonolith.Modules.Orders.Application.UserRegisteredIntegrationEventHandler",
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
            "ModularMonolith.Modules.Orders.Application.UserProfileUpdatedIntegrationEventHandler",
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
            "ModularMonolith.Modules.Orders.Application.OrderStockReservedIntegrationEventHandler",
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
            "ModularMonolith.Modules.Orders.Application.OrderStockRejectedIntegrationEventHandler",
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
            "ModularMonolith.Modules.Orders.Application.ShipmentDispatchedIntegrationEventHandler",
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
            "ModularMonolith.Modules.Orders.Application.ShipmentDeliveredIntegrationEventHandler",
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
    "apply_orders_migrations",
    "build_orders_module",
    "create_orders_router",
]
