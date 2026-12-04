from __future__ import annotations

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse

from orbit.common.application import AuthContext
from orbit.common.presentation import problem_response, require_permission
from orbit.modules.orders.application import GetOrdersQuery, OrdersApplication
from orbit.modules.orders.presentation.orders.serializer import serialize_order
from orbit.modules.orders.presentation.permissions import ORDERS_MANAGE, ORDERS_READ


def register_get_orders_endpoint(router: APIRouter, app_service: OrdersApplication) -> None:
    @router.get("/api/orders")
    async def get_orders(
        mineOnly: bool | None = None,
        status: str | None = None,
        page: int = 1,
        pageSize: int = 25,
        auth: AuthContext = Depends(require_permission(ORDERS_READ)),
    ) -> Response:
        can_manage_all = ORDERS_MANAGE in auth.permissions
        filter_customer_id = auth.user_id if (mineOnly is True or not can_manage_all) else None

        res = await app_service.get_orders(
            GetOrdersQuery(
                customer_id=filter_customer_id,
                status=status,
                page=page,
                page_size=pageSize,
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        paged = res.value
        return JSONResponse(
            status_code=200,
            content={
                "items": [serialize_order(o) for o in paged.items],
                "page": paged.page,
                "pageSize": paged.page_size,
                "totalCount": paged.total_count,
                "hasNextPage": paged.has_next_page,
                "hasPreviousPage": paged.has_previous_page,
            },
        )
