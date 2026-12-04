from __future__ import annotations

from uuid import UUID

from fastapi import APIRouter, Depends, Response
from pydantic import BaseModel, ConfigDict

from orbit.common.application import AuthContext
from orbit.common.presentation import no_content_response, problem_response, require_permission
from orbit.modules.shipments.application import DispatchShipmentCommand, ShipmentsApplication
from orbit.modules.shipments.presentation.permissions import SHIPMENTS_MANAGE


class DispatchShipmentRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    carrier: str = ""
    trackingCode: str | None = None


def register_dispatch_shipment_endpoint(router: APIRouter, app_service: ShipmentsApplication) -> None:
    @router.post("/api/shipments/{shipment_id}/dispatch", status_code=204)
    async def dispatch_shipment(
        shipment_id: UUID,
        body: DispatchShipmentRequest,
        _auth: AuthContext = Depends(require_permission(SHIPMENTS_MANAGE)),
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
