from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse

from modular_monolith.common.auth import AuthContext
from modular_monolith.common.database import PostgresQueryExecutor
from modular_monolith.common.domain import Result
from modular_monolith.common.web import optional_authentication, problem_response
from modular_monolith.modules.inventory.features.permissions import INVENTORY_MODIFY


@dataclass(frozen=True)
class InventoryOverviewResponse:
    quantity_on_hand: int
    quantity_reserved: int
    available_quantity: int
    # None, like the quantity on order, for a caller who may not read purchase orders.
    outstanding_purchase_order_count: int | None
    quantity_on_order: int | None


class GetInventoryOverviewQueryHandler:
    _SQL = """
        SELECT
            s.on_hand AS quantity_on_hand,
            s.reserved AS quantity_reserved,
            s.on_hand - s.reserved AS available_quantity,
            p.outstanding AS outstanding_purchase_order_count,
            p.on_order AS quantity_on_order
        FROM (
            SELECT
                COALESCE(SUM(quantity_on_hand), 0)::bigint AS on_hand,
                COALESCE(SUM(quantity_reserved), 0)::bigint AS reserved
            FROM inventory.stock_items
        ) s
        LEFT JOIN (
            SELECT
                COUNT(*)::int AS outstanding,
                COALESCE(SUM(ordered_quantity - received_quantity), 0)::bigint AS on_order
            FROM inventory.purchase_orders
            WHERE status IN ('Open', 'PartiallyReceived')
        ) p ON %s::boolean
    """

    def __init__(self, db: PostgresQueryExecutor) -> None:
        self._db = db

    async def handle(self, include_purchase_orders: bool) -> Result[InventoryOverviewResponse]:
        [row] = await self._db.fetch_all(self._SQL, (include_purchase_orders,))
        return Result.success(InventoryOverviewResponse(**row))


def register_get_inventory_overview_endpoint(
    router: APIRouter, handler: Callable[[bool], Awaitable[Result[InventoryOverviewResponse]]]
) -> None:
    @router.get("/api/inventory/overview")
    async def get_inventory_overview(auth: AuthContext | None = Depends(optional_authentication)) -> Response:
        # Stock is public, purchase orders are not: the same rules as their lists.
        res = await handler(auth is not None and INVENTORY_MODIFY in auth.permissions)
        if res.is_failure:
            return problem_response(res.error)
        ov = res.value
        return JSONResponse(
            status_code=200,
            content={
                "quantityOnHand": ov.quantity_on_hand,
                "quantityReserved": ov.quantity_reserved,
                "availableQuantity": ov.available_quantity,
                "outstandingPurchaseOrderCount": ov.outstanding_purchase_order_count,
                "quantityOnOrder": ov.quantity_on_order,
            },
        )
