from __future__ import annotations

from datetime import datetime
from decimal import Decimal
from typing import Any
from uuid import UUID

from modular_monolith.common.database import ModuleDatabase, is_unique_violation
from modular_monolith.modules.orders.database.schema import ORDERS_SCHEMA
from modular_monolith.modules.orders.domain import Customer, Order, OrderStatus

IDEMPOTENCY_KEY_INDEX = "ix_orders_customer_id_idempotency_key"


def is_idempotency_key_conflict(error: BaseException) -> bool:
    """True when `error` is the unique violation of (customer_id, idempotency_key)."""
    return is_unique_violation(error, IDEMPOTENCY_KEY_INDEX)


class OrdersDb(ModuleDatabase):
    """The orders module database: its unit of work plus every query and write against the `orders` schema."""

    def __init__(self, pool: Any) -> None:
        super().__init__(pool, "Orders", ORDERS_SCHEMA, "OrdersDbContext")

    _CUSTOMER_SELECT = "SELECT id, email, first_name, last_name, created_at_utc FROM orders.customers WHERE id = %s"

    # The placeholder order placement writes when no Users event has arrived yet. Its profile_updated_at_utc
    # stays NULL, so any Users event replaces it.
    _CUSTOMER_INSERT_FALLBACK = """
        INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc)
        VALUES (%s, %s, %s, %s, %s)
        ON CONFLICT (id) DO NOTHING
    """

    # Users events for one user can be handled in any order: the row keeps the profile of the newest event.
    # `<=` lets a redelivery rewrite the same values.
    _CUSTOMER_UPSERT_PROFILE = """
        INSERT INTO orders.customers AS c (id, email, first_name, last_name, created_at_utc, profile_updated_at_utc)
        VALUES (%s, %s, %s, %s, %s, %s)
        ON CONFLICT (id) DO UPDATE
        SET email = EXCLUDED.email,
            first_name = EXCLUDED.first_name,
            last_name = EXCLUDED.last_name,
            profile_updated_at_utc = EXCLUDED.profile_updated_at_utc
        WHERE c.profile_updated_at_utc IS NULL OR c.profile_updated_at_utc <= EXCLUDED.profile_updated_at_utc
    """

    async def get_customer(self, customer_id: UUID) -> Customer | None:
        scope = self.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._CUSTOMER_SELECT, (customer_id,))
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

    _CUSTOMER_AND_REPLAYED_ORDER_SELECT = """
        SELECT c.id, c.email, c.first_name, c.last_name, c.created_at_utc,
               (SELECT o.id FROM orders.orders o
                WHERE o.customer_id = %s AND o.idempotency_key = %s) AS replayed_order_id
        FROM (SELECT %s::uuid AS id) AS requested
        LEFT JOIN orders.customers c ON c.id = requested.id
    """

    async def get_customer_and_replayed_order(
        self, customer_id: UUID, idempotency_key: str | None
    ) -> tuple[Customer | None, UUID | None]:
        """The customer, and the order they already placed with `idempotency_key` when the request carries one.
        Both in one statement: one pooled connection and one round trip. Either can be missing without the other."""
        async with self.read_connection() as conn, conn.cursor() as cur:
            await cur.execute(self._CUSTOMER_AND_REPLAYED_ORDER_SELECT, (customer_id, idempotency_key, customer_id))
            row = await cur.fetchone()
        customer = (
            None
            if row["id"] is None
            else Customer(
                customer_id=row["id"],
                email=row["email"],
                first_name=row["first_name"],
                last_name=row["last_name"],
                created_at_utc=row["created_at_utc"],
            )
        )
        return customer, row["replayed_order_id"]

    def insert_fallback_customer(self, customer: Customer) -> None:
        scope = self.require_scope()
        scope.track(customer)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._CUSTOMER_INSERT_FALLBACK,
                    (
                        customer.id,
                        customer.email,
                        customer.first_name,
                        customer.last_name,
                        customer.created_at_utc,
                    ),
                )

        scope.stage(_op)

    def upsert_customer_profile(self, customer: Customer, profile_updated_at_utc: datetime) -> None:
        """Writes the profile a Users event carried, unless the row already holds a newer one.
        `profile_updated_at_utc` is when that event occurred."""
        scope = self.require_scope()
        scope.track(customer)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._CUSTOMER_UPSERT_PROFILE,
                    (
                        customer.id,
                        customer.email,
                        customer.first_name,
                        customer.last_name,
                        customer.created_at_utc,
                        profile_updated_at_utc,
                    ),
                )

        scope.stage(_op)

    _ORDER_SELECT_HEAD = """
        SELECT id, order_number, customer_id, customer_name, customer_email,
               shipping_street, shipping_city, shipping_country, shipping_postal_code,
               currency, total_amount, status, carrier, tracking_code,
               rejection_reason, cancellation_reason, idempotency_key, fulfilment_started_at_utc,
               created_at_utc, updated_at_utc
        FROM orders.orders
        WHERE id = %s
        FOR UPDATE
    """

    # The order and its lines in one statement: one round trip whatever the size of the order. The foreign key of
    # the lines is checked when the statement ends, so both rows are there by then.
    _ORDER_INSERT = """
        WITH new_order AS (
            INSERT INTO orders.orders (
                id, order_number, customer_id, customer_name, customer_email,
                shipping_street, shipping_city, shipping_country, shipping_postal_code,
                currency, total_amount, status, carrier, tracking_code,
                rejection_reason, cancellation_reason, idempotency_key, fulfilment_started_at_utc,
                created_at_utc, updated_at_utc
            )
            VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
        )
        INSERT INTO orders.order_items (
            id, order_id, product_id, sku, product_name, quantity, unit_price, line_total
        )
        SELECT unnest(%s::uuid[]), %s, unnest(%s::uuid[]), unnest(%s::text[]),
               unnest(%s::text[]), unnest(%s::int4[]), unnest(%s::numeric[]), unnest(%s::numeric[])
    """

    _ORDER_UPDATE_HEAD = """
        UPDATE orders.orders
        SET status = %s,
            carrier = %s,
            tracking_code = %s,
            rejection_reason = %s,
            cancellation_reason = %s,
            fulfilment_started_at_utc = %s,
            updated_at_utc = %s
        WHERE id = %s
    """

    async def get_order(self, order_id: UUID) -> Order | None:
        """The order locked for a state change, without its lines: no state change reads or writes them,
        so they are not loaded (the read side loads them for the API)."""
        scope = self.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._ORDER_SELECT_HEAD, (order_id,))
            head = await cur.fetchone()
            if head is None:
                return None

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
            items=[],
            idempotency_key=head["idempotency_key"],
            fulfilment_started_at_utc=head["fulfilment_started_at_utc"],
        )
        scope.track(order)
        return order

    async def find_order_id_by_idempotency_key(self, customer_id: UUID, key: str) -> UUID | None:
        """The order this customer already placed with `key`, if any."""
        async with self.read_connection() as conn, conn.cursor() as cur:
            await cur.execute(
                "SELECT id FROM orders.orders WHERE customer_id = %s AND idempotency_key = %s",
                (customer_id, key),
            )
            row = await cur.fetchone()
        return None if row is None else row["id"]

    def insert_order(self, order: Order) -> None:
        scope = self.require_scope()
        scope.track(order)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                items = order.items
                await cur.execute(
                    self._ORDER_INSERT,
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
                        order.idempotency_key,
                        order.fulfilment_started_at_utc,
                        order.created_at_utc,
                        order.updated_at_utc,
                        [item.id for item in items],
                        order.id,
                        [item.product_id for item in items],
                        [item.sku for item in items],
                        [item.product_name for item in items],
                        [item.quantity for item in items],
                        [item.unit_price for item in items],
                        [item.line_total for item in items],
                    ),
                )

        scope.stage(_op)

    def update_order(self, order: Order) -> None:
        scope = self.require_scope()
        scope.track(order)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._ORDER_UPDATE_HEAD,
                    (
                        str(order.status),
                        order.carrier,
                        order.tracking_code,
                        order.rejection_reason,
                        order.cancellation_reason,
                        order.fulfilment_started_at_utc,
                        order.updated_at_utc,
                        order.id,
                    ),
                )

        scope.stage(_op)
