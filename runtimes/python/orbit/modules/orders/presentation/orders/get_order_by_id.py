from __future__ import annotations

from uuid import UUID

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse

from orbit.common.application import AuthContext
from orbit.common.presentation import problem_response, require_permission
from orbit.modules.orders.application import OrdersApplication
from orbit.modules.orders.presentation.orders.serializer import serialize_order
from orbit.modules.orders.presentation.permissions import ORDERS_MANAGE, ORDERS_READ


def register_get_order_by_id_endpoint(router: APIRouter, app_service: OrdersApplication) -> None:
    @router.get("/api/orders/{order_id}")
    async def get_order_by_id(
        order_id: UUID,
        auth: AuthContext = Depends(require_permission(ORDERS_READ)),
    ) -> Response:
        customer_id = None if ORDERS_MANAGE in auth.permissions else auth.user_id
        res = await app_service.get_order_by_id(order_id, customer_id)
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=serialize_order(res.value))
