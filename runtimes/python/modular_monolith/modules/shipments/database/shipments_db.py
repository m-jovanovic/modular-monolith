from __future__ import annotations

from typing import Any
from uuid import UUID

from modular_monolith.common.database import ModuleDatabase
from modular_monolith.modules.shipments.database.schema import SHIPMENTS_SCHEMA
from modular_monolith.modules.shipments.domain import Shipment, ShipmentItem, ShipmentStatus


class ShipmentsDb(ModuleDatabase):
    """The shipments module database: its unit of work plus every query and write against the `shipments` schema."""

    def __init__(self, pool: Any) -> None:
        super().__init__(pool, "Shipments", SHIPMENTS_SCHEMA, "ShipmentsDbContext")

    _SHIPMENT_SELECT_BY_ID = """
        SELECT id, shipment_number, order_id, order_number, recipient_name,
               shipping_street, shipping_city, shipping_country, shipping_postal_code,
               status, carrier, tracking_code, created_at_utc, updated_at_utc,
               dispatched_at_utc, delivered_at_utc
        FROM shipments.shipments
        WHERE id = %s
    """

    _SHIPMENT_SELECT_BY_ORDER_ID = """
        SELECT id, shipment_number, order_id, order_number, recipient_name,
               shipping_street, shipping_city, shipping_country, shipping_postal_code,
               status, carrier, tracking_code, created_at_utc, updated_at_utc,
               dispatched_at_utc, delivered_at_utc
        FROM shipments.shipments
        WHERE order_id = %s
    """

    _SHIPMENT_SELECT_ITEMS = """
        SELECT id, shipment_id, product_id, sku, product_name, quantity
        FROM shipments.shipment_items
        WHERE shipment_id = %s
    """

    _SHIPMENT_INSERT_HEAD = """
        INSERT INTO shipments.shipments (
            id, shipment_number, order_id, order_number, recipient_name,
            shipping_street, shipping_city, shipping_country, shipping_postal_code,
            status, carrier, tracking_code, created_at_utc, updated_at_utc,
            dispatched_at_utc, delivered_at_utc, customer_id
        )
        VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
    """

    _SHIPMENT_INSERT_ITEM = """
        INSERT INTO shipments.shipment_items (
            id, shipment_id, product_id, sku, product_name, quantity
        )
        VALUES (%s, %s, %s, %s, %s, %s)
    """

    _SHIPMENT_UPDATE_HEAD = """
        UPDATE shipments.shipments
        SET status = %s,
            carrier = %s,
            tracking_code = %s,
            updated_at_utc = %s,
            dispatched_at_utc = %s,
            delivered_at_utc = %s
        WHERE id = %s
    """

    async def _hydrate(self, head: dict[str, Any] | None, conn: Any) -> Shipment | None:
        if head is None:
            return None
        async with conn.cursor() as cur:
            await cur.execute(self._SHIPMENT_SELECT_ITEMS, (head["id"],))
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
        self.require_scope().track(s)
        return s

    async def lock_order(self, order_id: UUID) -> None:
        async with self.require_scope().conn.cursor() as cur:
            await cur.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s::uuid::text, 0))", (order_id,))

    async def is_order_cancelled(self, order_id: UUID) -> bool:
        async with self.require_scope().conn.cursor() as cur:
            await cur.execute("SELECT 1 FROM shipments.cancelled_orders WHERE order_id = %s", (order_id,))
            return await cur.fetchone() is not None

    async def record_cancellation(self, order_id: UUID) -> None:
        async with self.require_scope().conn.cursor() as cur:
            await cur.execute(
                "INSERT INTO shipments.cancelled_orders (order_id) VALUES (%s) ON CONFLICT DO NOTHING", (order_id,)
            )

    async def get_shipment(self, shipment_id: UUID) -> Shipment | None:
        scope = self.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SHIPMENT_SELECT_BY_ID, (shipment_id,))
            head = await cur.fetchone()
        return await self._hydrate(head, scope.conn)

    async def get_shipment_by_order_id(self, order_id: UUID) -> Shipment | None:
        scope = self.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SHIPMENT_SELECT_BY_ORDER_ID, (order_id,))
            head = await cur.fetchone()
        return await self._hydrate(head, scope.conn)

    def insert_shipment(self, shipment: Shipment, customer_id: UUID | None = None) -> None:
        scope = self.require_scope()
        scope.track(shipment)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._SHIPMENT_INSERT_HEAD,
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
                        customer_id,
                    ),
                )
                for item in shipment.items:
                    await cur.execute(
                        self._SHIPMENT_INSERT_ITEM,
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

    def update_shipment(self, shipment: Shipment) -> None:
        scope = self.require_scope()
        scope.track(shipment)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._SHIPMENT_UPDATE_HEAD,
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
