from __future__ import annotations

from uuid import UUID

from fastapi import APIRouter, Body, Depends, Response
from pydantic import BaseModel, ConfigDict

from orbit.common.application import AuthContext
from orbit.common.presentation import no_content_response, problem_response, require_permission
from orbit.modules.orders.application import CancelOrderCommand, OrdersApplication
from orbit.modules.orders.presentation.permissions import ORDERS_CREATE


class CancelOrderRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    reason: str | None = None


def register_cancel_order_endpoint(router: APIRouter, app_service: OrdersApplication) -> None:
    @router.post("/api/orders/{order_id}/cancel", status_code=204)
    async def cancel_order(
        order_id: UUID,
        body: CancelOrderRequest | None = Body(default=None),
        _auth: AuthContext = Depends(require_permission(ORDERS_CREATE)),
    ) -> Response:
        reason = body.reason if body and body.reason is not None else "Cancelled via API"
        res = await app_service.cancel_order(CancelOrderCommand(order_id=order_id, reason=reason))
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()
