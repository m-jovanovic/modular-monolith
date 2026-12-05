from uuid import UUID

from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.inventory.domain.purchase_orders.purchase_order import PurchaseOrder


class PurchaseOrderRepository:
    def __init__(self, db: ModuleDatabase) -> None:
        self._db = db

    async def insert(self, order: PurchaseOrder) -> None:
        async with self._db.require_scope().conn.cursor() as cur:
            await cur.execute(
                """
                INSERT INTO inventory.purchase_orders
                    (id, product_id, supplier, ordered_quantity, received_quantity, status,
                     created_at_utc, updated_at_utc)
                VALUES (%s, %s, %s, %s, %s, %s, %s, %s)
            """,
                (
                    order.id,
                    order.product_id,
                    order.supplier,
                    order.ordered_quantity,
                    order.received_quantity,
                    order.status,
                    order.created_at_utc,
                    order.updated_at_utc,
                ),
            )

    async def lock(self, order_id: UUID) -> PurchaseOrder | None:
        async with self._db.require_scope().conn.cursor() as cur:
            await cur.execute(
                """
                SELECT id, product_id, supplier, ordered_quantity, received_quantity, status,
                       created_at_utc, updated_at_utc
                FROM inventory.purchase_orders WHERE id = %s FOR UPDATE
            """,
                (order_id,),
            )
            row = await cur.fetchone()
            return PurchaseOrder(**row) if row else None

    async def update(self, order: PurchaseOrder) -> None:
        async with self._db.require_scope().conn.cursor() as cur:
            await cur.execute(
                """
                UPDATE inventory.purchase_orders SET received_quantity = %s, status = %s, updated_at_utc = %s
                WHERE id = %s
            """,
                (order.received_quantity, order.status, order.updated_at_utc, order.id),
            )

    async def get_receipt(self, order_id: UUID, reference: str) -> int | None:
        async with self._db.require_scope().conn.cursor() as cur:
            await cur.execute(
                """
                SELECT quantity FROM inventory.purchase_order_receipts
                WHERE purchase_order_id = %s AND receipt_reference = %s
            """,
                (order_id, reference),
            )
            row = await cur.fetchone()
            return row["quantity"] if row else None

    async def record_receipt(self, order_id: UUID, reference: str, quantity: int) -> None:
        async with self._db.require_scope().conn.cursor() as cur:
            await cur.execute(
                """
                INSERT INTO inventory.purchase_order_receipts (purchase_order_id, receipt_reference, quantity)
                VALUES (%s, %s, %s)
            """,
                (order_id, reference, quantity),
            )
