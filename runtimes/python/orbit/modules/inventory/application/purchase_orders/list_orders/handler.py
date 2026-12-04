from orbit.common.application import DbQueryExecutor
from orbit.modules.inventory.application.purchase_orders.list_orders.response import PurchaseOrderResponse


class ListPurchaseOrdersHandler:
    def __init__(self, db: DbQueryExecutor) -> None:
        self.db = db

    async def handle(self) -> list[PurchaseOrderResponse]:
        rows = await self.db.fetch_all("""
            SELECT p.id, p.product_id AS "productId", s.sku, s.product_name AS "productName", p.supplier,
                   p.ordered_quantity AS "orderedQuantity", p.received_quantity AS "receivedQuantity", p.status,
                   p.created_at_utc AS "createdAtUtc", p.updated_at_utc AS "updatedAtUtc"
            FROM inventory.purchase_orders p
            JOIN inventory.stock_items s ON s.product_id = p.product_id
            ORDER BY p.created_at_utc DESC, p.id DESC
        """)
        return [PurchaseOrderResponse(**row) for row in rows]
