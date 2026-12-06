from __future__ import annotations

from datetime import datetime
from typing import Any
from uuid import UUID

from fastapi import APIRouter

from modular_monolith.common.application import Clock, DbQueryExecutor, EventBus
from modular_monolith.common.event_bus import TopicSubscriptionRegistry
from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.inventory.contracts import OrderStockReservedIntegrationEvent
from modular_monolith.modules.orders.contracts import OrderCancelledIntegrationEvent
from modular_monolith.modules.shipments.database.inbox_sql import SHIPMENTS_INBOX_SQL
from modular_monolith.modules.shipments.database.migrations import apply_shipments_migrations
from modular_monolith.modules.shipments.database.outbox_sql import SHIPMENTS_OUTBOX_SQL
from modular_monolith.modules.shipments.database.schema import SHIPMENTS_SCHEMA
from modular_monolith.modules.shipments.database.shipment_repository import ShipmentRepository
from modular_monolith.modules.shipments.domain import ShipmentDeliveredDomainEvent, ShipmentDispatchedDomainEvent
from modular_monolith.modules.shipments.features.application import ShipmentsApplication
from modular_monolith.modules.shipments.features.cancel_shipment_by_order import (
    CancelShipmentByOrderCommandHandler,
    OrderCancelledIntegrationEventHandler,
)
from modular_monolith.modules.shipments.features.confirm_shipment_delivery import (
    ConfirmShipmentDeliveryCommandHandler,
    ShipmentDeliveredDomainEventHandler,
    register_confirm_shipment_delivery_endpoint,
)
from modular_monolith.modules.shipments.features.create_shipment_for_order import (
    CreateShipmentForOrderCommandHandler,
    OrderStockReservedIntegrationEventHandler,
)
from modular_monolith.modules.shipments.features.dispatch_shipment import (
    DispatchShipmentCommandHandler,
    ShipmentDispatchedDomainEventHandler,
    register_dispatch_shipment_endpoint,
)
from modular_monolith.modules.shipments.features.get_shipment_by_id import (
    GetShipmentByIdQueryHandler,
    register_get_shipment_by_id_endpoint,
)
from modular_monolith.modules.shipments.features.get_shipments import (
    GetShipmentsQueryHandler,
    register_get_shipments_endpoint,
)
from modular_monolith.modules.shipments.features.mark_shipment_packed import (
    MarkShipmentPackedCommandHandler,
    register_mark_shipment_packed_endpoint,
)
from modular_monolith.modules.shipments.features.start_shipment_picking import (
    StartShipmentPickingCommandHandler,
    register_start_shipment_picking_endpoint,
)


def create_shipments_router(app_service: ShipmentsApplication) -> APIRouter:
    router = APIRouter(tags=["Shipments"])
    register_get_shipments_endpoint(router, app_service.get_shipments)
    register_get_shipment_by_id_endpoint(router, app_service.get_shipment_by_id)
    register_start_shipment_picking_endpoint(router, app_service.start_picking)
    register_mark_shipment_packed_endpoint(router, app_service.mark_packed)
    register_dispatch_shipment_endpoint(router, app_service.dispatch_shipment)
    register_confirm_shipment_delivery_endpoint(router, app_service.confirm_delivery)
    return router


def build_shipments_module(
    pool: Any,
    query_executor: DbQueryExecutor,
    event_bus: EventBus,
    registry: TopicSubscriptionRegistry,
    clock: Clock,
) -> tuple[ShipmentsApplication, ModuleDatabase]:
    module_db = ModuleDatabase(
        pool=pool,
        module_name="Shipments",
        schema_name=SHIPMENTS_SCHEMA,
        db_context_name="ShipmentsDbContext",
        outbox_sql=SHIPMENTS_OUTBOX_SQL,
        inbox_sql=SHIPMENTS_INBOX_SQL,
    )
    repo = ShipmentRepository(module_db)

    create_for_order_h = CreateShipmentForOrderCommandHandler(repo, clock, module_db)
    start_picking_h = StartShipmentPickingCommandHandler(repo, clock, module_db)
    mark_packed_h = MarkShipmentPackedCommandHandler(repo, clock, module_db)
    dispatch_h = DispatchShipmentCommandHandler(repo, clock, module_db)
    deliver_h = ConfirmShipmentDeliveryCommandHandler(repo, clock, module_db)
    cancel_by_order_h = CancelShipmentByOrderCommandHandler(repo, clock, module_db)

    get_shipments_q = GetShipmentsQueryHandler(query_executor)
    get_by_id_q = GetShipmentByIdQueryHandler(query_executor)

    dispatched_ev_h = ShipmentDispatchedDomainEventHandler(event_bus)
    delivered_ev_h = ShipmentDeliveredDomainEventHandler(event_bus)

    module_db.register_domain_event(
        ShipmentDispatchedDomainEvent,
        "ModularMonolith.Modules.Shipments.Domain.Shipments.ShipmentDispatchedDomainEvent",
        serialize=lambda ev: {
            "id": str(ev.id),
            "occurredOnUtc": ev.occurred_on_utc.isoformat(),
            "shipmentId": str(ev.shipment_id),
            "shipmentNumber": ev.shipment_number,
            "orderId": str(ev.order_id),
            "carrier": ev.carrier,
            "trackingCode": ev.tracking_code,
        },
        deserialize=lambda d: ShipmentDispatchedDomainEvent(
            id=UUID(d["id"]),
            occurred_on_utc=datetime.fromisoformat(d["occurredOnUtc"]),
            shipment_id=UUID(d["shipmentId"]),
            shipment_number=str(d["shipmentNumber"]),
            order_id=UUID(d["orderId"]),
            carrier=str(d["carrier"]),
            tracking_code=str(d["trackingCode"]),
        ),
        handlers=[("ShipmentDispatchedDomainEventHandler", dispatched_ev_h.handle)],
    )
    module_db.register_domain_event(
        ShipmentDeliveredDomainEvent,
        "ModularMonolith.Modules.Shipments.Domain.Shipments.ShipmentDeliveredDomainEvent",
        serialize=lambda ev: {
            "id": str(ev.id),
            "occurredOnUtc": ev.occurred_on_utc.isoformat(),
            "shipmentId": str(ev.shipment_id),
            "shipmentNumber": ev.shipment_number,
            "orderId": str(ev.order_id),
            "deliveredAtUtc": ev.delivered_at_utc.isoformat(),
        },
        deserialize=lambda d: ShipmentDeliveredDomainEvent(
            id=UUID(d["id"]),
            occurred_on_utc=datetime.fromisoformat(d["occurredOnUtc"]),
            shipment_id=UUID(d["shipmentId"]),
            shipment_number=str(d["shipmentNumber"]),
            order_id=UUID(d["orderId"]),
            delivered_at_utc=datetime.fromisoformat(d["deliveredAtUtc"]),
        ),
        handlers=[("ShipmentDeliveredDomainEventHandler", delivered_ev_h.handle)],
    )

    stock_reserved_ie_h = OrderStockReservedIntegrationEventHandler(create_for_order_h)
    order_cancelled_ie_h = OrderCancelledIntegrationEventHandler(cancel_by_order_h)

    registry.subscribe(
        OrderStockReservedIntegrationEvent,
        "shipments.order-stock-reserved",
        "OrderStockReservedIntegrationEventHandler",
        module_db.wrap_inbox_handler(
            "ModularMonolith.Modules.Shipments.Application.OrderStockReservedIntegrationEventHandler",
            lambda ev: {"id": str(ev.id), "orderId": str(ev.order_id)},
            stock_reserved_ie_h.handle,
            subscription_name="shipments.order-stock-reserved",
        ),
    )
    registry.subscribe(
        OrderCancelledIntegrationEvent,
        "shipments.order-cancelled",
        "OrderCancelledIntegrationEventHandler",
        module_db.wrap_inbox_handler(
            "ModularMonolith.Modules.Shipments.Application.OrderCancelledIntegrationEventHandler",
            lambda ev: {"id": str(ev.id), "orderId": str(ev.order_id)},
            order_cancelled_ie_h.handle,
            subscription_name="shipments.order-cancelled",
        ),
    )

    shipments_app = ShipmentsApplication(
        get_shipments=get_shipments_q.handle,
        get_shipment_by_id=get_by_id_q.handle,
        start_picking=module_db.wrap_command(start_picking_h.handle),
        mark_packed=module_db.wrap_command(mark_packed_h.handle),
        dispatch_shipment=module_db.wrap_command(dispatch_h.handle),
        confirm_delivery=module_db.wrap_command(deliver_h.handle),
    )
    return shipments_app, module_db


__all__ = [
    "apply_shipments_migrations",
    "build_shipments_module",
    "create_shipments_router",
]
