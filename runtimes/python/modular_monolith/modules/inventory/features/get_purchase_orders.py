from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from datetime import datetime
from typing import Any
from uuid import UUID

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse

from modular_monolith.common.auth import AuthContext
from modular_monolith.common.database import PostgresQueryExecutor, Query, where_clause
from modular_monolith.common.kernel import PagedList, normalize_paging
from modular_monolith.common.web import QueryText, format_utc, require_permission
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
    _COUNT_SQL = "SELECT COUNT(*)::int AS total FROM inventory.purchase_orders p "
    _JOIN_STOCK_SQL = " JOIN inventory.stock_items s ON s.product_id = p.product_id "
    _SQL = """
        SELECT p.id, p.product_id AS "productId", s.sku, s.product_name AS "productName", p.supplier,
               p.ordered_quantity AS "orderedQuantity", p.received_quantity AS "receivedQuantity", p.status,
               p.created_at_utc AS "createdAtUtc", p.updated_at_utc AS "updatedAtUtc"
        FROM inventory.purchase_orders p
    """
    _PAGE_SQL = """
        ORDER BY p.created_at_utc DESC, p.id DESC
        LIMIT %s OFFSET %s
    """
    # The last value is the number that the console shows for a purchase order: PO- and the start of its ID.
    _SEARCH_FILTER = (
        "(s.sku || ' ' || p.supplier || ' ' || s.product_name || ' PO-' || left(p.id::text, 8))"
        " COLLATE pg_c_utf8 ILIKE %s::text"
    )

    def __init__(self, db: PostgresQueryExecutor) -> None:
        self.db = db

    async def handle(
        self,
        page: int | None = None,
        page_size: int | None = None,
        search_term: str | None = None,
        status: str | None = None,
    ) -> PagedList[PurchaseOrderResponse]:
        clean_page, clean_size, offset = normalize_paging(page, page_size)
        search = search_term.strip() if search_term and search_term.strip() else None
        status = status.strip() if status and status.strip() else None
        filters: list[Query] = []
        if status == "Outstanding":
            filters.append(("p.status IN ('Open', 'PartiallyReceived')", ()))
        elif status is not None:
            filters.append(("p.status = %s::text", (status,)))
        if search is not None:
            filters.append((self._SEARCH_FILTER, (f"%{search}%",)))
        where, filter_params = where_clause(filters)
        count_join = self._JOIN_STOCK_SQL if search is not None else ""
        total, rows = await self.db.fetch_page(
            (self._COUNT_SQL + count_join + where, filter_params),
            (
                self._SQL + self._JOIN_STOCK_SQL + where + self._PAGE_SQL,
                (*filter_params, clean_size, offset),
            ),
        )
        items = [PurchaseOrderResponse(**row) for row in rows]
        return PagedList(items=items, page=clean_page, page_size=clean_size, total_count=total)


def register_list_purchase_orders(
    router: APIRouter,
    handler: Callable[[int | None, int | None, str | None, str | None], Awaitable[PagedList[PurchaseOrderResponse]]],
) -> None:
    @router.get("/api/inventory/purchase-orders")
    async def list_purchase_orders(
        status: QueryText | None = None,
        search: QueryText | None = None,
        page: int | None = None,
        pageSize: int | None = None,
        _auth: AuthContext = Depends(require_permission(INVENTORY_MODIFY)),
    ) -> Response:
        paged = await handler(page, pageSize, search, status)
        return JSONResponse(status_code=200, content=paged.to_json(serialize_purchase_order))


def serialize_purchase_order(po: PurchaseOrderResponse) -> dict[str, Any]:
    return {
        "id": str(po.id),
        "productId": str(po.productId),
        "sku": po.sku,
        "productName": po.productName,
        "supplier": po.supplier,
        "orderedQuantity": po.orderedQuantity,
        "receivedQuantity": po.receivedQuantity,
        "status": po.status,
        "createdAtUtc": format_utc(po.createdAtUtc),
        "updatedAtUtc": format_utc(po.updatedAtUtc),
    }
