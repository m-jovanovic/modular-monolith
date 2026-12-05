from __future__ import annotations

from collections.abc import Sequence
from typing import Any
from uuid import UUID

from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.inventory.domain import (
    ReservationStatus,
    StockItem,
    StockMovement,
    StockReservation,
    StockReservationLine,
)


class StockRepository:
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

    async def lock_order(self, order_id: UUID) -> None:
        async with self._db.require_scope().conn.cursor() as cur:
            await cur.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s::uuid::text, 0))", (order_id,))

    async def is_order_cancelled(self, order_id: UUID) -> bool:
        async with self._db.require_scope().conn.cursor() as cur:
            await cur.execute("SELECT 1 FROM inventory.cancelled_orders WHERE order_id = %s", (order_id,))
            return await cur.fetchone() is not None

    async def record_cancellation(self, order_id: UUID) -> None:
        async with self._db.require_scope().conn.cursor() as cur:
            await cur.execute(
                "INSERT INTO inventory.cancelled_orders (order_id) VALUES (%s) ON CONFLICT DO NOTHING", (order_id,)
            )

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
