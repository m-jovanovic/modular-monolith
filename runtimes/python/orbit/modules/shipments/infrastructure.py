from __future__ import annotations

from datetime import datetime
from typing import Any
from uuid import UUID

from orbit.common.application import Clock, DbQueryExecutor, EventBus
from orbit.common.event_bus import TopicSubscriptionRegistry
from orbit.common.infrastructure import InboxSql, ModuleDatabase, OutboxSql
from orbit.modules.inventory.integration_events import OrderStockReservedIntegrationEvent
from orbit.modules.orders.integration_events import OrderCancelledIntegrationEvent
from orbit.modules.shipments.application import (
    CancelShipmentByOrderCommandHandler,
    ConfirmShipmentDeliveryCommandHandler,
    CreateShipmentForOrderCommandHandler,
    DispatchShipmentCommandHandler,
    GetShipmentByIdQueryHandler,
    GetShipmentsQueryHandler,
    MarkShipmentPackedCommandHandler,
    OrderCancelledIntegrationEventHandler,
    OrderStockReservedIntegrationEventHandler,
    ShipmentDeliveredDomainEventHandler,
    ShipmentDispatchedDomainEventHandler,
    ShipmentsApplication,
    StartShipmentPickingCommandHandler,
)
from orbit.modules.shipments.domain import (
    Shipment,
    ShipmentDeliveredDomainEvent,
    ShipmentDispatchedDomainEvent,
    ShipmentItem,
    ShipmentStatus,
)

SHIPMENTS_MIGRATION_DDL = """
CREATE SCHEMA IF NOT EXISTS shipments;

CREATE TABLE IF NOT EXISTS shipments.schema_migrations (
    version varchar(150) PRIMARY KEY,
    applied_at_utc timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS shipments.outbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    trace_parent varchar(128) NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NULL,
    error varchar(2000) NULL
);
CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
    ON shipments.outbox_messages (processed_on_utc, occurred_on_utc);

CREATE TABLE IF NOT EXISTS shipments.outbox_message_consumers (
    outbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (outbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS shipments.inbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS shipments.inbox_message_consumers (
    inbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (inbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS shipments.shipments (
    id uuid PRIMARY KEY,
    shipment_number varchar(40) NOT NULL,
    order_id uuid NOT NULL,
    order_number varchar(40) NOT NULL,
    recipient_name varchar(200) NOT NULL,
    shipping_street varchar(250) NOT NULL,
    shipping_city varchar(100) NOT NULL,
    shipping_country varchar(100) NOT NULL,
    shipping_postal_code varchar(30) NOT NULL,
    status varchar(30) NOT NULL,
    carrier varchar(80) NULL,
    tracking_code varchar(80) NULL,
    created_at_utc timestamptz NOT NULL,
    updated_at_utc timestamptz NOT NULL,
    dispatched_at_utc timestamptz NULL,
    delivered_at_utc timestamptz NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_shipments_shipment_number ON shipments.shipments (shipment_number);
CREATE UNIQUE INDEX IF NOT EXISTS ix_shipments_order_id ON shipments.shipments (order_id);
CREATE INDEX IF NOT EXISTS ix_shipments_status ON shipments.shipments (status);

CREATE TABLE IF NOT EXISTS shipments.shipment_items (
    id uuid PRIMARY KEY,
    shipment_id uuid NOT NULL REFERENCES shipments.shipments(id) ON DELETE CASCADE,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    product_name varchar(200) NOT NULL,
    quantity integer NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_shipment_items_shipment_id ON shipments.shipment_items (shipment_id);
"""

_RECORD_MIGRATION_SQL = (
    "INSERT INTO shipments.schema_migrations (version) VALUES (%s) ON CONFLICT (version) DO NOTHING"
)

_SHIPMENTS_OUTBOX_SQL = OutboxSql(
    insert_message=(
        "INSERT INTO shipments.outbox_messages "
        "(id, type, content, trace_parent, occurred_on_utc, processed_on_utc, error) "
        "VALUES (%s, %s, %s::jsonb, %s, %s, NULL, NULL)"
    ),
    fetch_unprocessed=(
        "SELECT id, type, content, trace_parent, occurred_on_utc "
        "FROM shipments.outbox_messages "
        "WHERE processed_on_utc IS NULL "
        "ORDER BY occurred_on_utc ASC LIMIT %s"
    ),
    check_consumer="SELECT 1 FROM shipments.outbox_message_consumers WHERE outbox_message_id = %s AND name = %s",
    insert_consumer=(
        "INSERT INTO shipments.outbox_message_consumers (outbox_message_id, name) "
        "VALUES (%s, %s) ON CONFLICT (outbox_message_id, name) DO NOTHING"
    ),
    mark_processed="UPDATE shipments.outbox_messages SET processed_on_utc = %s, error = %s WHERE id = %s",
)

_SHIPMENTS_INBOX_SQL = InboxSql(
    check_consumer="SELECT 1 FROM shipments.inbox_message_consumers WHERE inbox_message_id = %s AND name = %s",
    insert_message=(
        "INSERT INTO shipments.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc) "
        "VALUES (%s, %s, %s::jsonb, %s, %s) ON CONFLICT (id) DO NOTHING"
    ),
    insert_consumer="INSERT INTO shipments.inbox_message_consumers (inbox_message_id, name) VALUES (%s, %s)",
)


async def apply_shipments_migrations(pool: Any) -> None:
    async with pool.connection() as conn, conn.transaction(), conn.cursor() as cur:
        await cur.execute(SHIPMENTS_MIGRATION_DDL)
        await cur.execute(_RECORD_MIGRATION_SQL, ("20261202105313_InitialCreate",))


class PostgresShipmentRepository:
    _SELECT_BY_ID = """
        SELECT id, shipment_number, order_id, order_number, recipient_name,
               shipping_street, shipping_city, shipping_country, shipping_postal_code,
               status, carrier, tracking_code, created_at_utc, updated_at_utc,
               dispatched_at_utc, delivered_at_utc
        FROM shipments.shipments
        WHERE id = %s
    """
    _SELECT_BY_ORDER_ID = """
        SELECT id, shipment_number, order_id, order_number, recipient_name,
               shipping_street, shipping_city, shipping_country, shipping_postal_code,
               status, carrier, tracking_code, created_at_utc, updated_at_utc,
               dispatched_at_utc, delivered_at_utc
        FROM shipments.shipments
        WHERE order_id = %s
    """
    _SELECT_ITEMS = """
        SELECT id, shipment_id, product_id, sku, product_name, quantity
        FROM shipments.shipment_items
        WHERE shipment_id = %s
    """
    _INSERT_HEAD = """
        INSERT INTO shipments.shipments (
            id, shipment_number, order_id, order_number, recipient_name,
            shipping_street, shipping_city, shipping_country, shipping_postal_code,
            status, carrier, tracking_code, created_at_utc, updated_at_utc,
            dispatched_at_utc, delivered_at_utc
        )
        VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
    """
    _INSERT_ITEM = """
        INSERT INTO shipments.shipment_items (
            id, shipment_id, product_id, sku, product_name, quantity
        )
        VALUES (%s, %s, %s, %s, %s, %s)
    """
    _UPDATE_HEAD = """
        UPDATE shipments.shipments
        SET status = %s,
            carrier = %s,
            tracking_code = %s,
            updated_at_utc = %s,
            dispatched_at_utc = %s,
            delivered_at_utc = %s
        WHERE id = %s
    """

    def __init__(self, module_db: ModuleDatabase) -> None:
        self._db = module_db

    async def _hydrate(self, head: dict[str, Any] | None, conn: Any) -> Shipment | None:
        if head is None:
            return None
        async with conn.cursor() as cur:
            await cur.execute(self._SELECT_ITEMS, (head["id"],))
            item_rows = await cur.fetchall()
        items = [
            ShipmentItem(
                id=ir["id"],
                shipment_id=ir["shipment_id"],
                product_id=ir["product_id"],
                sku=ir["sku"],
                product_name=ir["product_name"],
                quantity=int(ir["quantity"]),
            )
            for ir in item_rows
        ]
        s = Shipment(
            shipment_id=head["id"],
            shipment_number=head["shipment_number"],
            order_id=head["order_id"],
            order_number=head["order_number"],
            recipient_name=head["recipient_name"],
            shipping_street=head["shipping_street"],
            shipping_city=head["shipping_city"],
            shipping_country=head["shipping_country"],
            shipping_postal_code=head["shipping_postal_code"],
            status=ShipmentStatus(head["status"]),
            carrier=head["carrier"],
            tracking_code=head["tracking_code"],
            created_at_utc=head["created_at_utc"],
            updated_at_utc=head["updated_at_utc"],
            dispatched_at_utc=head["dispatched_at_utc"],
            delivered_at_utc=head["delivered_at_utc"],
            items=items,
        )
        self._db.require_scope().track(s)
        return s

    async def get_by_id(self, shipment_id: UUID) -> Shipment | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT_BY_ID, (shipment_id,))
            head = await cur.fetchone()
        return await self._hydrate(head, scope.conn)

    async def get_by_order_id(self, order_id: UUID) -> Shipment | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT_BY_ORDER_ID, (order_id,))
            head = await cur.fetchone()
        return await self._hydrate(head, scope.conn)

    def insert(self, shipment: Shipment) -> None:
        scope = self._db.require_scope()
        scope.track(shipment)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._INSERT_HEAD,
                    (
                        shipment.id,
                        shipment.shipment_number,
                        shipment.order_id,
                        shipment.order_number,
                        shipment.recipient_name,
                        shipment.shipping_street,
                        shipment.shipping_city,
                        shipment.shipping_country,
                        shipment.shipping_postal_code,
                        str(shipment.status),
                        shipment.carrier,
                        shipment.tracking_code,
                        shipment.created_at_utc,
                        shipment.updated_at_utc,
                        shipment.dispatched_at_utc,
                        shipment.delivered_at_utc,
                    ),
                )
                for item in shipment.items:
                    await cur.execute(
                        self._INSERT_ITEM,
                        (
                            item.id,
                            item.shipment_id,
                            item.product_id,
                            item.sku,
                            item.product_name,
                            item.quantity,
                        ),
                    )

        scope.stage(_op)

    def update(self, shipment: Shipment) -> None:
        scope = self._db.require_scope()
        scope.track(shipment)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._UPDATE_HEAD,
                    (
                        str(shipment.status),
                        shipment.carrier,
                        shipment.tracking_code,
                        shipment.updated_at_utc,
                        shipment.dispatched_at_utc,
                        shipment.delivered_at_utc,
                        shipment.id,
                    ),
                )

        scope.stage(_op)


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
        schema_name="shipments",
        db_context_name="ShipmentsDbContext",
        outbox_sql=_SHIPMENTS_OUTBOX_SQL,
        inbox_sql=_SHIPMENTS_INBOX_SQL,
    )
    repo = PostgresShipmentRepository(module_db)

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
        "Orbit.Modules.Shipments.Domain.Shipments.ShipmentDispatchedDomainEvent",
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
        "Orbit.Modules.Shipments.Domain.Shipments.ShipmentDeliveredDomainEvent",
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
            "Orbit.Modules.Shipments.Application.OrderStockReservedIntegrationEventHandler",
            lambda ev: {"id": str(ev.id), "orderId": str(ev.order_id)},
            stock_reserved_ie_h.handle,
        ),
    )
    registry.subscribe(
        OrderCancelledIntegrationEvent,
        "shipments.order-cancelled",
        "OrderCancelledIntegrationEventHandler",
        module_db.wrap_inbox_handler(
            "Orbit.Modules.Shipments.Application.OrderCancelledIntegrationEventHandler",
            lambda ev: {"id": str(ev.id), "orderId": str(ev.order_id)},
            order_cancelled_ie_h.handle,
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
