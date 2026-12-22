from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from decimal import Decimal
from uuid import UUID

from fastapi import APIRouter, Depends, Response

from modular_monolith.common.auth import AuthContext
from modular_monolith.common.database import PostgresQueryExecutor, where_clause
from modular_monolith.common.domain import Result
from modular_monolith.common.web import ExactJSONResponse, problem_response, require_permission, to_money
from modular_monolith.modules.orders.features.permissions import ORDERS_MANAGE, ORDERS_READ


@dataclass(frozen=True)
class GetOrdersOverviewQuery:
    pass


@dataclass(frozen=True)
class OrdersOverviewResponse:
    total_orders: int
    pending_stock_count: int
    confirmed_count: int
    shipped_count: int
    delivered_count: int
    rejected_or_cancelled_count: int
    # Revenue per currency, ordered by currency: amounts in different currencies are never added together.
    confirmed_revenue_by_currency: tuple[tuple[str, Decimal], ...]


class GetOrdersOverviewQueryHandler:
    # One row per currency, so the counts and the revenue come out of one pass over the orders.
    _SQL = """
        SELECT
            currency,
            COUNT(*)::int AS total_orders,
            COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS pending_stock_count,
            COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS confirmed_count,
            COUNT(*) FILTER (WHERE status = 'Shipped')::int AS shipped_count,
            COUNT(*) FILTER (WHERE status = 'Delivered')::int AS delivered_count,
            COUNT(*) FILTER (WHERE status IN ('StockRejected', 'CancellationPending', 'Cancelled'))::int
                AS rejected_or_cancelled_count,
            SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')) AS confirmed_revenue
        FROM orders.orders
    """

    def __init__(self, db: PostgresQueryExecutor) -> None:
        self._db = db

    async def handle(self, customer_id: UUID | None = None) -> Result[OrdersOverviewResponse]:
        where, params = where_clause([("customer_id = %s", (customer_id,))] if customer_id is not None else [])
        rows = await self._db.fetch_all(self._SQL + where + " GROUP BY currency ORDER BY currency", params)
        return Result.success(
            OrdersOverviewResponse(
                total_orders=sum(r["total_orders"] for r in rows),
                pending_stock_count=sum(r["pending_stock_count"] for r in rows),
                confirmed_count=sum(r["confirmed_count"] for r in rows),
                shipped_count=sum(r["shipped_count"] for r in rows),
                delivered_count=sum(r["delivered_count"] for r in rows),
                rejected_or_cancelled_count=sum(r["rejected_or_cancelled_count"] for r in rows),
                confirmed_revenue_by_currency=tuple(
                    (r["currency"], r["confirmed_revenue"]) for r in rows if r["confirmed_revenue"] is not None
                ),
            )
        )


def register_get_orders_overview_endpoint(
    router: APIRouter, handler: Callable[[UUID | None], Awaitable[Result[OrdersOverviewResponse]]]
) -> None:
    @router.get("/api/orders/overview")
    async def get_orders_overview(
        auth: AuthContext = Depends(require_permission(ORDERS_READ)),
    ) -> Response:
        customer_id = None if ORDERS_MANAGE in auth.permissions else auth.user_id
        res = await handler(customer_id)
        if res.is_failure:
            return problem_response(res.error)
        ov = res.value
        return ExactJSONResponse(
            status_code=200,
            content={
                "totalOrders": ov.total_orders,
                "pendingStockCount": ov.pending_stock_count,
                "confirmedCount": ov.confirmed_count,
                "shippedCount": ov.shipped_count,
                "deliveredCount": ov.delivered_count,
                "rejectedOrCancelledCount": ov.rejected_or_cancelled_count,
                "confirmedRevenueByCurrency": [
                    {"currency": currency, "amount": to_money(amount)}
                    for currency, amount in ov.confirmed_revenue_by_currency
                ],
            },
        )
