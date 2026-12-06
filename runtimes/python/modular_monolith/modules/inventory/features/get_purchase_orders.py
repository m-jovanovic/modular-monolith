from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from datetime import datetime
from uuid import UUID

from fastapi import APIRouter, Depends

from modular_monolith.common.auth import AuthContext
from modular_monolith.common.database import PostgresQueryExecutor
from modular_monolith.common.web import require_permission
from modular_monolith.modules.inventory.features.permissions import INVENTORY_MODIFY


@dataclass(frozen=True)
class PurchaseOrderResponse:
    id: UUID
    productId: UUID
    sku: str
    productName: str
    supplier: str
    orderedQuantity: int
    receivedQuantity: int
    status: str
    createdAtUtc: datetime
    updatedAtUtc: datetime


class ListPurchaseOrdersHandler:
    def __init__(self, db: PostgresQueryExecutor) -> None:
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


def register_list_purchase_orders(
    router: APIRouter, handler: Callable[[], Awaitable[list[PurchaseOrderResponse]]]
) -> None:
    @router.get("/api/inventory/purchase-orders")
    async def list_purchase_orders(
        _auth: AuthContext = Depends(require_permission(INVENTORY_MODIFY)),
    ) -> list[PurchaseOrderResponse]:
        return await handler()
