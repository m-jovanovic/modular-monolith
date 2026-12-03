from __future__ import annotations

from typing import Any
from uuid import UUID

from fastapi import APIRouter, Body, Depends, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict

from orbit.common.application import AuthContext
from orbit.common.presentation import (
    format_utc,
    no_content_response,
    problem_response,
    require_permission,
    to_money,
)
from orbit.modules.orders.application import (
    CancelOrderCommand,
    GetOrdersQuery,
    OrderResponse,
    OrdersApplication,
    PlaceOrderCommand,
    PlaceOrderLineRequest,
)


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


class CancelOrderRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    reason: str | None = None


def _serialize_order(o: OrderResponse) -> dict[str, Any]:
    return {
        "id": str(o.id),
        "orderNumber": o.order_number,
        "customerId": str(o.customer_id),
        "customerName": o.customer_name,
        "customerEmail": o.customer_email,
        "shippingStreet": o.shipping_street,
        "shippingCity": o.shipping_city,
        "shippingCountry": o.shipping_country,
        "shippingPostalCode": o.shipping_postal_code,
        "currency": o.currency,
        "totalAmount": to_money(o.total_amount),
        "status": o.status,
        "carrier": o.carrier,
        "trackingCode": o.tracking_code,
        "rejectionReason": o.rejection_reason,
        "cancellationReason": o.cancellation_reason,
        "createdAtUtc": format_utc(o.created_at_utc),
        "updatedAtUtc": format_utc(o.updated_at_utc),
        "items": [
            {
                "id": str(i.id),
                "productId": str(i.product_id),
                "sku": i.sku,
                "productName": i.product_name,
                "quantity": i.quantity,
                "unitPrice": to_money(i.unit_price),
                "lineTotal": to_money(i.line_total),
            }
            for i in o.items
        ],
    }


def create_orders_router(app_service: OrdersApplication) -> APIRouter:
    router = APIRouter(tags=["Orders"])

    @router.post("/api/orders", status_code=201)
    async def place_order(
        body: PlaceOrderRequest,
        auth: AuthContext = Depends(require_permission("orders:create")),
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

    @router.get("/api/orders")
    async def get_orders(
        mineOnly: bool | None = None,
        status: str | None = None,
        page: int = 1,
        pageSize: int = 25,
        auth: AuthContext = Depends(require_permission("orders:read")),
    ) -> Response:
        can_manage_all = "orders:manage" in auth.permissions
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
                "items": [_serialize_order(o) for o in paged.items],
                "page": paged.page,
                "pageSize": paged.page_size,
                "totalCount": paged.total_count,
                "hasNextPage": paged.has_next_page,
                "hasPreviousPage": paged.has_previous_page,
            },
        )

    @router.get("/api/orders/overview")
    async def get_orders_overview(
        _auth: AuthContext = Depends(require_permission("orders:read")),
    ) -> Response:
        res = await app_service.get_overview()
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

    @router.get("/api/orders/{order_id}")
    async def get_order_by_id(
        order_id: UUID,
        _auth: AuthContext = Depends(require_permission("orders:read")),
    ) -> Response:
        res = await app_service.get_order_by_id(order_id)
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=_serialize_order(res.value))

    @router.post("/api/orders/{order_id}/cancel", status_code=204)
    async def cancel_order(
        order_id: UUID,
        body: CancelOrderRequest | None = Body(default=None),
        _auth: AuthContext = Depends(require_permission("orders:create")),
    ) -> Response:
        reason = body.reason if body and body.reason is not None else "Cancelled via API"
        res = await app_service.cancel_order(CancelOrderCommand(order_id=order_id, reason=reason))
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()

    return router
