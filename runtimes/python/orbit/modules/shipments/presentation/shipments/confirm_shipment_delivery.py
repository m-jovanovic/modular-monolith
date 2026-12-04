from __future__ import annotations

from uuid import UUID

from fastapi import APIRouter, Depends, Response

from orbit.common.application import AuthContext
from orbit.common.presentation import no_content_response, problem_response, require_permission
from orbit.modules.shipments.application import ShipmentsApplication
from orbit.modules.shipments.presentation.permissions import SHIPMENTS_MANAGE


def register_confirm_shipment_delivery_endpoint(router: APIRouter, app_service: ShipmentsApplication) -> None:
    @router.post("/api/shipments/{shipment_id}/deliver", status_code=204)
    async def confirm_delivery(
        shipment_id: UUID,
        _auth: AuthContext = Depends(require_permission(SHIPMENTS_MANAGE)),
    ) -> Response:
        res = await app_service.confirm_delivery(shipment_id)
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()
