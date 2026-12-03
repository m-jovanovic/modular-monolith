from __future__ import annotations

from datetime import datetime
from decimal import Decimal
from typing import Any
from uuid import UUID

from orbit.common.application import Clock, DbQueryExecutor, EventBus
from orbit.common.event_bus import TopicSubscriptionRegistry
from orbit.common.infrastructure import InboxSql, ModuleDatabase, OutboxSql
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
    Customer,
    Order,
    OrderCancelledDomainEvent,
    OrderItem,
    OrderLineSnapshot,
    OrderPlacedDomainEvent,
    OrderStatus,
)
from orbit.modules.shipments.integration_events import (
    ShipmentDeliveredIntegrationEvent,
    ShipmentDispatchedIntegrationEvent,
)
from orbit.modules.users.integration_events import (
    UserProfileUpdatedIntegrationEvent,
    UserRegisteredIntegrationEvent,
)

ORDERS_MIGRATION_DDL = """
CREATE SCHEMA IF NOT EXISTS orders;

CREATE TABLE IF NOT EXISTS orders.schema_migrations (
    version varchar(150) PRIMARY KEY,
    applied_at_utc timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS orders.outbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    trace_parent varchar(128) NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NULL,
    error varchar(2000) NULL
);
CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
    ON orders.outbox_messages (processed_on_utc, occurred_on_utc);

CREATE TABLE IF NOT EXISTS orders.outbox_message_consumers (
    outbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (outbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS orders.inbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS orders.inbox_message_consumers (
    inbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (inbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS orders.customers (
    id uuid PRIMARY KEY,
    email varchar(256) NOT NULL,
    first_name varchar(100) NOT NULL,
    last_name varchar(100) NOT NULL,
    created_at_utc timestamptz NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_customers_email ON orders.customers (email);

CREATE TABLE IF NOT EXISTS orders.orders (
    id uuid PRIMARY KEY,
    order_number varchar(40) NOT NULL,
    customer_id uuid NOT NULL,
    customer_name varchar(200) NOT NULL,
    customer_email varchar(256) NOT NULL,
    shipping_street varchar(250) NOT NULL,
    shipping_city varchar(100) NOT NULL,
    shipping_country varchar(100) NOT NULL,
    shipping_postal_code varchar(30) NOT NULL,
    currency varchar(3) NOT NULL,
    total_amount numeric(18,2) NOT NULL,
    status varchar(30) NOT NULL,
    carrier varchar(80) NULL,
    tracking_code varchar(80) NULL,
    rejection_reason varchar(1000) NULL,
    cancellation_reason varchar(500) NULL,
    created_at_utc timestamptz NOT NULL,
    updated_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_orders_order_number ON orders.orders (order_number);
CREATE INDEX IF NOT EXISTS ix_orders_customer_id_created_at_utc ON orders.orders (customer_id, created_at_utc);
CREATE INDEX IF NOT EXISTS ix_orders_status ON orders.orders (status);

CREATE TABLE IF NOT EXISTS orders.order_items (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES orders.orders(id) ON DELETE CASCADE,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    product_name varchar(200) NOT NULL,
    quantity integer NOT NULL,
    unit_price numeric(18,2) NOT NULL,
    line_total numeric(18,2) NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_order_items_order_id ON orders.order_items (order_id);
"""

_RECORD_MIGRATION_SQL = (
    "INSERT INTO orders.schema_migrations (version) VALUES (%s) ON CONFLICT (version) DO NOTHING"
)

_ORDERS_OUTBOX_SQL = OutboxSql(
    insert_message=(
        "INSERT INTO orders.outbox_messages "
        "(id, type, content, trace_parent, occurred_on_utc, processed_on_utc, error) "
        "VALUES (%s, %s, %s::jsonb, %s, %s, NULL, NULL)"
    ),
    fetch_unprocessed=(
        "SELECT id, type, content, trace_parent, occurred_on_utc "
        "FROM orders.outbox_messages "
        "WHERE processed_on_utc IS NULL "
        "ORDER BY occurred_on_utc ASC LIMIT %s"
    ),
    check_consumer="SELECT 1 FROM orders.outbox_message_consumers WHERE outbox_message_id = %s AND name = %s",
    insert_consumer=(
        "INSERT INTO orders.outbox_message_consumers (outbox_message_id, name) "
        "VALUES (%s, %s) ON CONFLICT (outbox_message_id, name) DO NOTHING"
    ),
    mark_processed="UPDATE orders.outbox_messages SET processed_on_utc = %s, error = %s WHERE id = %s",
)

_ORDERS_INBOX_SQL = InboxSql(
    check_consumer="SELECT 1 FROM orders.inbox_message_consumers WHERE inbox_message_id = %s AND name = %s",
    insert_message=(
        "INSERT INTO orders.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc) "
        "VALUES (%s, %s, %s::jsonb, %s, %s) ON CONFLICT (id) DO NOTHING"
    ),
    insert_consumer="INSERT INTO orders.inbox_message_consumers (inbox_message_id, name) VALUES (%s, %s)",
)


async def apply_orders_migrations(pool: Any) -> None:
    async with pool.connection() as conn, conn.transaction(), conn.cursor() as cur:
        await cur.execute(ORDERS_MIGRATION_DDL)
        await cur.execute(_RECORD_MIGRATION_SQL, ("20261202105303_InitialCreate",))


class PostgresCustomerRepository:
    _SELECT = "SELECT id, email, first_name, last_name, created_at_utc FROM orders.customers WHERE id = %s"
    _INSERT = """
        INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc)
        VALUES (%s, %s, %s, %s, %s)
        ON CONFLICT (id) DO UPDATE
        SET email = EXCLUDED.email,
            first_name = EXCLUDED.first_name,
            last_name = EXCLUDED.last_name
    """
    _UPDATE = "UPDATE orders.customers SET first_name = %s, last_name = %s WHERE id = %s"

    def __init__(self, module_db: ModuleDatabase) -> None:
        self._db = module_db

    async def get_by_id(self, customer_id: UUID) -> Customer | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT, (customer_id,))
            row = await cur.fetchone()
        if row is None:
            return None
        c = Customer(
            customer_id=row["id"],
            email=row["email"],
            first_name=row["first_name"],
            last_name=row["last_name"],
            created_at_utc=row["created_at_utc"],
        )
        scope.track(c)
        return c

    def insert(self, customer: Customer) -> None:
        scope = self._db.require_scope()
        scope.track(customer)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._INSERT,
                    (
                        customer.id,
                        customer.email,
                        customer.first_name,
                        customer.last_name,
                        customer.created_at_utc,
                    ),
                )

        scope.stage(_op)

    def update(self, customer: Customer) -> None:
        scope = self._db.require_scope()
        scope.track(customer)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(self._UPDATE, (customer.first_name, customer.last_name, customer.id))

        scope.stage(_op)


class PostgresOrderRepository:
    _SELECT_HEAD = """
        SELECT id, order_number, customer_id, customer_name, customer_email,
               shipping_street, shipping_city, shipping_country, shipping_postal_code,
               currency, total_amount, status, carrier, tracking_code,
               rejection_reason, cancellation_reason, created_at_utc, updated_at_utc
        FROM orders.orders
        WHERE id = %s
    """
    _SELECT_ITEMS = """
        SELECT id, order_id, product_id, sku, product_name, quantity, unit_price, line_total
        FROM orders.order_items
        WHERE order_id = %s
    """
    _INSERT_HEAD = """
        INSERT INTO orders.orders (
            id, order_number, customer_id, customer_name, customer_email,
            shipping_street, shipping_city, shipping_country, shipping_postal_code,
            currency, total_amount, status, carrier, tracking_code,
            rejection_reason, cancellation_reason, created_at_utc, updated_at_utc
        )
        VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
    """
    _INSERT_ITEM = """
        INSERT INTO orders.order_items (
            id, order_id, product_id, sku, product_name, quantity, unit_price, line_total
        )
        VALUES (%s, %s, %s, %s, %s, %s, %s, %s)
    """
    _UPDATE_HEAD = """
        UPDATE orders.orders
        SET status = %s,
            carrier = %s,
            tracking_code = %s,
            rejection_reason = %s,
            cancellation_reason = %s,
            updated_at_utc = %s
        WHERE id = %s
    """

    def __init__(self, module_db: ModuleDatabase) -> None:
        self._db = module_db

    async def get_by_id(self, order_id: UUID) -> Order | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT_HEAD, (order_id,))
            head = await cur.fetchone()
            if head is None:
                return None
            await cur.execute(self._SELECT_ITEMS, (order_id,))
            item_rows = await cur.fetchall()

        items = [
            OrderItem(
                id=ir["id"],
                order_id=ir["order_id"],
                product_id=ir["product_id"],
                sku=ir["sku"],
                product_name=ir["product_name"],
                quantity=int(ir["quantity"]),
                unit_price=Decimal(str(ir["unit_price"])),
                line_total=Decimal(str(ir["line_total"])),
            )
            for ir in item_rows
        ]
        order = Order(
            order_id=head["id"],
            order_number=head["order_number"],
            customer_id=head["customer_id"],
            customer_name=head["customer_name"],
            customer_email=head["customer_email"],
            shipping_street=head["shipping_street"],
            shipping_city=head["shipping_city"],
            shipping_country=head["shipping_country"],
            shipping_postal_code=head["shipping_postal_code"],
            currency=head["currency"],
            total_amount=Decimal(str(head["total_amount"])),
            status=OrderStatus(head["status"]),
            carrier=head["carrier"],
            tracking_code=head["tracking_code"],
            rejection_reason=head["rejection_reason"],
            cancellation_reason=head["cancellation_reason"],
            created_at_utc=head["created_at_utc"],
            updated_at_utc=head["updated_at_utc"],
            items=items,
        )
        scope.track(order)
        return order

    def insert(self, order: Order) -> None:
        scope = self._db.require_scope()
        scope.track(order)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._INSERT_HEAD,
                    (
                        order.id,
                        order.order_number,
                        order.customer_id,
                        order.customer_name,
                        order.customer_email,
                        order.shipping_street,
                        order.shipping_city,
                        order.shipping_country,
                        order.shipping_postal_code,
                        order.currency,
                        order.total_amount,
                        str(order.status),
                        order.carrier,
                        order.tracking_code,
                        order.rejection_reason,
                        order.cancellation_reason,
                        order.created_at_utc,
                        order.updated_at_utc,
                    ),
                )
                for item in order.items:
                    await cur.execute(
                        self._INSERT_ITEM,
                        (
                            item.id,
                            item.order_id,
                            item.product_id,
                            item.sku,
                            item.product_name,
                            item.quantity,
                            item.unit_price,
                            item.line_total,
                        ),
                    )

        scope.stage(_op)

    def update(self, order: Order) -> None:
        scope = self._db.require_scope()
        scope.track(order)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._UPDATE_HEAD,
                    (
                        str(order.status),
                        order.carrier,
                        order.tracking_code,
                        order.rejection_reason,
                        order.cancellation_reason,
                        order.updated_at_utc,
                        order.id,
                    ),
                )

        scope.stage(_op)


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
        schema_name="orders",
        db_context_name="OrdersDbContext",
        outbox_sql=_ORDERS_OUTBOX_SQL,
        inbox_sql=_ORDERS_INBOX_SQL,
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
