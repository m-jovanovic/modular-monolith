from __future__ import annotations

from uuid import UUID

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict

from orbit.common.application import AuthContext
from orbit.common.presentation import problem_response, require_permission
from orbit.modules.orders.application import OrdersApplication, PlaceOrderCommand, PlaceOrderLineRequest
from orbit.modules.orders.presentation.permissions import ORDERS_CREATE


class OrderLineItemInput(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    productId: UUID
    quantity: int = 0


class PlaceOrderRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    recipientName: str | None = None
    shippingStreet: str = ""
    shippingCity: str = ""
    shippingCountry: str = ""
    shippingPostalCode: str = ""
    items: list[OrderLineItemInput] = []


def register_place_order_endpoint(router: APIRouter, app_service: OrdersApplication) -> None:
    @router.post("/api/orders", status_code=201)
    async def place_order(
        body: PlaceOrderRequest,
        auth: AuthContext = Depends(require_permission(ORDERS_CREATE)),
    ) -> Response:
        lines = tuple(PlaceOrderLineRequest(product_id=i.productId, quantity=i.quantity) for i in body.items)
        res = await app_service.place_order(
            PlaceOrderCommand(
                customer_id=auth.user_id,
                fallback_email=auth.email,
                recipient_name=body.recipientName,
                shipping_street=body.shippingStreet,
                shipping_city=body.shippingCity,
                shipping_country=body.shippingCountry,
                shipping_postal_code=body.shippingPostalCode,
                items=lines,
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(
            status_code=201,
            content={"orderId": str(res.value)},
            headers={"Location": f"/api/orders/{res.value}"},
        )
