from __future__ import annotations

from typing import Any
from uuid import UUID

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict

from orbit.common.application import AuthContext
from orbit.common.presentation import (
    format_utc,
    no_content_response,
    problem_response,
    require_permission,
)
from orbit.modules.shipments.application import (
    DispatchShipmentCommand,
    ShipmentResponse,
    ShipmentsApplication,
)


class DispatchShipmentRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    carrier: str = ""
    trackingCode: str | None = None


def _serialize_shipment(s: ShipmentResponse) -> dict[str, Any]:
    return {
        "id": str(s.id),
        "shipmentNumber": s.shipment_number,
        "orderId": str(s.order_id),
        "orderNumber": s.order_number,
        "recipientName": s.recipient_name,
        "shippingStreet": s.shipping_street,
        "shippingCity": s.shipping_city,
        "shippingCountry": s.shipping_country,
        "shippingPostalCode": s.shipping_postal_code,
        "status": s.status,
        "carrier": s.carrier,
        "trackingCode": s.tracking_code,
        "createdAtUtc": format_utc(s.created_at_utc),
        "dispatchedAtUtc": format_utc(s.dispatched_at_utc),
        "deliveredAtUtc": format_utc(s.delivered_at_utc),
        "items": [
            {
                "id": str(i.id),
                "productId": str(i.product_id),
                "sku": i.sku,
                "productName": i.product_name,
                "quantity": i.quantity,
            }
            for i in s.items
        ],
    }


def create_shipments_router(app_service: ShipmentsApplication) -> APIRouter:
    router = APIRouter(tags=["Shipments"])

    @router.get("/api/shipments")
    async def get_shipments(
        status: str | None = None,
        _auth: AuthContext = Depends(require_permission("shipments:read")),
    ) -> Response:
        res = await app_service.get_shipments(status)
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=[_serialize_shipment(s) for s in res.value])

    @router.get("/api/shipments/{shipment_id}")
    async def get_shipment_by_id(
        shipment_id: UUID,
        _auth: AuthContext = Depends(require_permission("shipments:read")),
    ) -> Response:
        res = await app_service.get_shipment_by_id(shipment_id)
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=_serialize_shipment(res.value))

    @router.post("/api/shipments/{shipment_id}/start-picking", status_code=204)
    async def start_picking(
        shipment_id: UUID,
        _auth: AuthContext = Depends(require_permission("shipments:manage")),
    ) -> Response:
        res = await app_service.start_picking(shipment_id)
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()

    @router.post("/api/shipments/{shipment_id}/pack", status_code=204)
    async def mark_packed(
        shipment_id: UUID,
        _auth: AuthContext = Depends(require_permission("shipments:manage")),
    ) -> Response:
        res = await app_service.mark_packed(shipment_id)
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()

    @router.post("/api/shipments/{shipment_id}/dispatch", status_code=204)
    async def dispatch_shipment(
        shipment_id: UUID,
        body: DispatchShipmentRequest,
        _auth: AuthContext = Depends(require_permission("shipments:manage")),
    ) -> Response:
        res = await app_service.dispatch_shipment(
            DispatchShipmentCommand(
                shipment_id=shipment_id,
                carrier=body.carrier,
                tracking_code=body.trackingCode,
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()

    @router.post("/api/shipments/{shipment_id}/deliver", status_code=204)
    async def confirm_delivery(
        shipment_id: UUID,
        _auth: AuthContext = Depends(require_permission("shipments:manage")),
    ) -> Response:
        res = await app_service.confirm_delivery(shipment_id)
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()

    return router
