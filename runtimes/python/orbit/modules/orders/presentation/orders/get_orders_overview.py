from __future__ import annotations

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse

from orbit.common.application import AuthContext
from orbit.common.presentation import problem_response, require_permission, to_money
from orbit.modules.orders.application import OrdersApplication
from orbit.modules.orders.presentation.permissions import ORDERS_MANAGE, ORDERS_READ


def register_get_orders_overview_endpoint(router: APIRouter, app_service: OrdersApplication) -> None:
    @router.get("/api/orders/overview")
    async def get_orders_overview(
        auth: AuthContext = Depends(require_permission(ORDERS_READ)),
    ) -> Response:
        customer_id = None if ORDERS_MANAGE in auth.permissions else auth.user_id
        res = await app_service.get_overview(customer_id)
        if res.is_failure:
            return problem_response(res.error)
        ov = res.value
        return JSONResponse(
            status_code=200,
            content={
                "totalOrders": ov.total_orders,
                "pendingStockCount": ov.pending_stock_count,
                "confirmedCount": ov.confirmed_count,
                "shippedCount": ov.shipped_count,
                "deliveredCount": ov.delivered_count,
                "rejectedOrCancelledCount": ov.rejected_or_cancelled_count,
                "confirmedRevenue": to_money(ov.confirmed_revenue),
            },
        )
