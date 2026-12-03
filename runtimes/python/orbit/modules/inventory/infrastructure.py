from __future__ import annotations

from collections.abc import Sequence
from datetime import datetime
from typing import Any
from uuid import UUID

from orbit.common.application import Clock, DbQueryExecutor, EventBus
from orbit.common.event_bus import TopicSubscriptionRegistry
from orbit.common.infrastructure import InboxSql, ModuleDatabase, OutboxSql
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
from orbit.modules.inventory.domain import (
    LowStockDetectedDomainEvent,
    OrderStockRejectedDomainEvent,
    OrderStockReservedDomainEvent,
    ReservationStatus,
    ReservedLineSnapshot,
    StockItem,
    StockMovement,
    StockReservation,
    StockReservationLine,
)
from orbit.modules.orders.integration_events import (
    OrderCancelledIntegrationEvent,
    OrderPlacedIntegrationEvent,
)
from orbit.modules.shipments.integration_events import ShipmentDispatchedIntegrationEvent

INVENTORY_MIGRATION_DDL = """
CREATE SCHEMA IF NOT EXISTS inventory;

CREATE TABLE IF NOT EXISTS inventory.schema_migrations (
    version varchar(150) PRIMARY KEY,
    applied_at_utc timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS inventory.outbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    trace_parent varchar(128) NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NULL,
    error varchar(2000) NULL
);
CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
    ON inventory.outbox_messages (processed_on_utc, occurred_on_utc);

CREATE TABLE IF NOT EXISTS inventory.outbox_message_consumers (
    outbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (outbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS inventory.inbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS inventory.inbox_message_consumers (
    inbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (inbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS inventory.stock_items (
    id uuid PRIMARY KEY,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    product_name varchar(200) NOT NULL,
    quantity_on_hand integer NOT NULL,
    quantity_reserved integer NOT NULL,
    reorder_threshold integer NOT NULL,
    is_discontinued boolean NOT NULL,
    updated_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_stock_items_product_id ON inventory.stock_items (product_id);
CREATE UNIQUE INDEX IF NOT EXISTS ix_stock_items_sku ON inventory.stock_items (sku);

CREATE TABLE IF NOT EXISTS inventory.stock_movements (
    id uuid PRIMARY KEY,
    stock_item_id uuid NOT NULL,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    movement_type varchar(30) NOT NULL,
    quantity_delta integer NOT NULL,
    reference varchar(250) NOT NULL,
    occurred_at_utc timestamptz NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_stock_movements_product_id_occurred_at_utc
    ON inventory.stock_movements (product_id, occurred_at_utc);

CREATE TABLE IF NOT EXISTS inventory.stock_reservations (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL,
    order_number varchar(40) NOT NULL,
    recipient_name varchar(200) NOT NULL,
    shipping_street varchar(250) NOT NULL,
    shipping_city varchar(100) NOT NULL,
    shipping_country varchar(100) NOT NULL,
    shipping_postal_code varchar(30) NOT NULL,
    status varchar(30) NOT NULL,
    rejection_reason varchar(1000) NULL,
    created_at_utc timestamptz NOT NULL,
    updated_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_stock_reservations_order_id ON inventory.stock_reservations (order_id);

CREATE TABLE IF NOT EXISTS inventory.stock_reservation_lines (
    id uuid PRIMARY KEY,
    stock_reservation_id uuid NOT NULL REFERENCES inventory.stock_reservations(id) ON DELETE CASCADE,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    product_name varchar(200) NOT NULL,
    quantity integer NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_stock_reservation_lines_stock_reservation_id
    ON inventory.stock_reservation_lines (stock_reservation_id);
"""

_RECORD_MIGRATION_SQL = (
    "INSERT INTO inventory.schema_migrations (version) VALUES (%s) ON CONFLICT (version) DO NOTHING"
)

_INVENTORY_OUTBOX_SQL = OutboxSql(
    insert_message=(
        "INSERT INTO inventory.outbox_messages "
        "(id, type, content, trace_parent, occurred_on_utc, processed_on_utc, error) "
        "VALUES (%s, %s, %s::jsonb, %s, %s, NULL, NULL)"
    ),
    fetch_unprocessed=(
        "SELECT id, type, content, trace_parent, occurred_on_utc "
        "FROM inventory.outbox_messages "
        "WHERE processed_on_utc IS NULL "
        "ORDER BY occurred_on_utc ASC LIMIT %s"
    ),
    check_consumer="SELECT 1 FROM inventory.outbox_message_consumers WHERE outbox_message_id = %s AND name = %s",
    insert_consumer=(
        "INSERT INTO inventory.outbox_message_consumers (outbox_message_id, name) "
        "VALUES (%s, %s) ON CONFLICT (outbox_message_id, name) DO NOTHING"
    ),
    mark_processed="UPDATE inventory.outbox_messages SET processed_on_utc = %s, error = %s WHERE id = %s",
)

_INVENTORY_INBOX_SQL = InboxSql(
    check_consumer="SELECT 1 FROM inventory.inbox_message_consumers WHERE inbox_message_id = %s AND name = %s",
    insert_message=(
        "INSERT INTO inventory.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc) "
        "VALUES (%s, %s, %s::jsonb, %s, %s) ON CONFLICT (id) DO NOTHING"
    ),
    insert_consumer="INSERT INTO inventory.inbox_message_consumers (inbox_message_id, name) VALUES (%s, %s)",
)


async def apply_inventory_migrations(pool: Any) -> None:
    async with pool.connection() as conn, conn.transaction(), conn.cursor() as cur:
        await cur.execute(INVENTORY_MIGRATION_DDL)
        await cur.execute(_RECORD_MIGRATION_SQL, ("20261202105254_InitialCreate",))


class PostgresStockRepository:
    _SELECT_BY_PRODUCT = """
        SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved,
               reorder_threshold, is_discontinued, updated_at_utc, xmin::text AS row_version
        FROM inventory.stock_items
        WHERE product_id = %s
    """
    _SELECT_FOR_UPDATE = """
        SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved,
               reorder_threshold, is_discontinued, updated_at_utc, xmin::text AS row_version
        FROM inventory.stock_items
        WHERE product_id = ANY(%s)
        ORDER BY product_id
        FOR UPDATE
    """
    _SELECT_RESERVATION = """
        SELECT id, order_id, order_number, recipient_name, shipping_street, shipping_city,
               shipping_country, shipping_postal_code, status, rejection_reason,
               created_at_utc, updated_at_utc
        FROM inventory.stock_reservations
        WHERE order_id = %s
    """
    _SELECT_RESERVATION_LINES = """
        SELECT id, stock_reservation_id, product_id, sku, product_name, quantity
        FROM inventory.stock_reservation_lines
        WHERE stock_reservation_id = %s
    """
    _INSERT_STOCK = """
        INSERT INTO inventory.stock_items (
            id, product_id, sku, product_name, quantity_on_hand, quantity_reserved,
            reorder_threshold, is_discontinued, updated_at_utc
        )
        VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s)
    """
    _UPDATE_STOCK_XMIN = """
        UPDATE inventory.stock_items
        SET quantity_on_hand = %s,
            quantity_reserved = %s,
            reorder_threshold = %s,
            is_discontinued = %s,
            updated_at_utc = %s
        WHERE id = %s AND xmin = %s::xid
        RETURNING xmin::text AS row_version
    """
    _UPDATE_STOCK_DIRECT = """
        UPDATE inventory.stock_items
        SET quantity_on_hand = %s,
            quantity_reserved = %s,
            reorder_threshold = %s,
            is_discontinued = %s,
            updated_at_utc = %s
        WHERE id = %s
        RETURNING xmin::text AS row_version
    """
    _INSERT_MOVEMENT = """
        INSERT INTO inventory.stock_movements (
            id, stock_item_id, product_id, sku, movement_type, quantity_delta, reference, occurred_at_utc
        )
        VALUES (%s, %s, %s, %s, %s, %s, %s, %s)
    """
    _INSERT_RESERVATION = """
        INSERT INTO inventory.stock_reservations (
            id, order_id, order_number, recipient_name, shipping_street, shipping_city,
            shipping_country, shipping_postal_code, status, rejection_reason,
            created_at_utc, updated_at_utc
        )
        VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
    """
    _INSERT_RESERVATION_LINE = """
        INSERT INTO inventory.stock_reservation_lines (
            id, stock_reservation_id, product_id, sku, product_name, quantity
        )
        VALUES (%s, %s, %s, %s, %s, %s)
    """
    _UPDATE_RESERVATION = """
        UPDATE inventory.stock_reservations
        SET status = %s,
            rejection_reason = %s,
            updated_at_utc = %s
        WHERE id = %s
    """

    def __init__(self, module_db: ModuleDatabase) -> None:
        self._db = module_db

    def _hydrate_stock(self, row: dict[str, Any]) -> StockItem:
        item = StockItem(
            stock_item_id=row["id"],
            product_id=row["product_id"],
            sku=row["sku"],
            product_name=row["product_name"],
            quantity_on_hand=int(row["quantity_on_hand"]),
            quantity_reserved=int(row["quantity_reserved"]),
            reorder_threshold=int(row["reorder_threshold"]),
            is_discontinued=bool(row["is_discontinued"]),
            updated_at_utc=row["updated_at_utc"],
            row_version=str(row["row_version"]) if row.get("row_version") is not None else None,
        )
        self._db.require_scope().track(item)
        return item

    async def get_by_product_id(self, product_id: UUID) -> StockItem | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT_BY_PRODUCT, (product_id,))
            row = await cur.fetchone()
        return self._hydrate_stock(row) if row is not None else None

    async def get_by_product_ids_for_update(self, product_ids: Sequence[UUID]) -> dict[UUID, StockItem]:
        if not product_ids:
            return {}
        ordered = sorted(product_ids)
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT_FOR_UPDATE, (ordered,))
            rows = await cur.fetchall()
        result: dict[UUID, StockItem] = {}
        for row in rows:
            item = self._hydrate_stock(row)
            result[item.product_id] = item
        return result

    async def get_reservation_by_order_id(self, order_id: UUID) -> StockReservation | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT_RESERVATION, (order_id,))
            head = await cur.fetchone()
            if head is None:
                return None
            await cur.execute(self._SELECT_RESERVATION_LINES, (head["id"],))
            line_rows = await cur.fetchall()

        lines = [
            StockReservationLine(
                id=lr["id"],
                stock_reservation_id=lr["stock_reservation_id"],
                product_id=lr["product_id"],
                sku=lr["sku"],
                product_name=lr["product_name"],
                quantity=int(lr["quantity"]),
            )
            for lr in line_rows
        ]
        res = StockReservation(
            reservation_id=head["id"],
            order_id=head["order_id"],
            order_number=head["order_number"],
            recipient_name=head["recipient_name"],
            shipping_street=head["shipping_street"],
            shipping_city=head["shipping_city"],
            shipping_country=head["shipping_country"],
            shipping_postal_code=head["shipping_postal_code"],
            status=ReservationStatus(head["status"]),
            rejection_reason=head["rejection_reason"],
            created_at_utc=head["created_at_utc"],
            updated_at_utc=head["updated_at_utc"],
            lines=lines,
        )
        scope.track(res)
        return res

    def insert_stock_item(self, item: StockItem) -> None:
        scope = self._db.require_scope()
        scope.track(item)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._INSERT_STOCK,
                    (
                        item.id,
                        item.product_id,
                        item.sku,
                        item.product_name,
                        item.quantity_on_hand,
                        item.quantity_reserved,
                        item.reorder_threshold,
                        item.is_discontinued,
                        item.updated_at_utc,
                    ),
                )

        scope.stage(_op)

    def update_stock_item(self, item: StockItem) -> None:
        scope = self._db.require_scope()
        scope.track(item)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                if item.row_version is not None:
                    await cur.execute(
                        self._UPDATE_STOCK_XMIN,
                        (
                            item.quantity_on_hand,
                            item.quantity_reserved,
                            item.reorder_threshold,
                            item.is_discontinued,
                            item.updated_at_utc,
                            item.id,
                            item.row_version,
                        ),
                    )
                    updated_row = await cur.fetchone()
                    if updated_row is None:
                        raise RuntimeError(f"Optimistic concurrency conflict on stock_item '{item.id}'.")
                    item.row_version = str(updated_row["row_version"])
                else:
                    await cur.execute(
                        self._UPDATE_STOCK_DIRECT,
                        (
                            item.quantity_on_hand,
                            item.quantity_reserved,
                            item.reorder_threshold,
                            item.is_discontinued,
                            item.updated_at_utc,
                            item.id,
                        ),
                    )
                    updated_row = await cur.fetchone()
                    if updated_row is not None:
                        item.row_version = str(updated_row["row_version"])

        scope.stage(_op)

    def insert_movement(self, movement: StockMovement) -> None:
        scope = self._db.require_scope()

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._INSERT_MOVEMENT,
                    (
                        movement.id,
                        movement.stock_item_id,
                        movement.product_id,
                        movement.sku,
                        str(movement.movement_type),
                        movement.quantity_delta,
                        movement.reference,
                        movement.occurred_at_utc,
                    ),
                )

        scope.stage(_op)

    def insert_reservation(self, reservation: StockReservation) -> None:
        scope = self._db.require_scope()
        scope.track(reservation)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._INSERT_RESERVATION,
                    (
                        reservation.id,
                        reservation.order_id,
                        reservation.order_number,
                        reservation.recipient_name,
                        reservation.shipping_street,
                        reservation.shipping_city,
                        reservation.shipping_country,
                        reservation.shipping_postal_code,
                        str(reservation.status),
                        reservation.rejection_reason,
                        reservation.created_at_utc,
                        reservation.updated_at_utc,
                    ),
                )
                for line in reservation.lines:
                    await cur.execute(
                        self._INSERT_RESERVATION_LINE,
                        (
                            line.id,
                            line.stock_reservation_id,
                            line.product_id,
                            line.sku,
                            line.product_name,
                            line.quantity,
                        ),
                    )

        scope.stage(_op)

    def update_reservation(self, reservation: StockReservation) -> None:
        scope = self._db.require_scope()
        scope.track(reservation)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._UPDATE_RESERVATION,
                    (
                        str(reservation.status),
                        reservation.rejection_reason,
                        reservation.updated_at_utc,
                        reservation.id,
                    ),
                )

        scope.stage(_op)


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
        schema_name="inventory",
        db_context_name="InventoryDbContext",
        outbox_sql=_INVENTORY_OUTBOX_SQL,
        inbox_sql=_INVENTORY_INBOX_SQL,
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
        ),
    )

    inventory_app = InventoryApplication(
        restock_item=module_db.wrap_command(restock_h.handle),
        adjust_stock=module_db.wrap_command(adjust_h.handle),
        get_stock_items=get_items_q.handle,
        get_stock_by_product=get_by_prod_q.handle,
        get_stock_movements=get_movements_q.handle,
    )
    return inventory_app, module_db
