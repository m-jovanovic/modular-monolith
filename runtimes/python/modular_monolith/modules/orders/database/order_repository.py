from __future__ import annotations

from decimal import Decimal
from typing import Any
from uuid import UUID

from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.orders.domain import Order, OrderItem, OrderStatus


class OrderRepository:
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
