from __future__ import annotations

from uuid import UUID

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse

from orbit.common.application import AuthContext
from orbit.common.presentation import problem_response, require_permission
from orbit.modules.shipments.application import ShipmentsApplication
from orbit.modules.shipments.presentation.permissions import SHIPMENTS_MANAGE, SHIPMENTS_READ
from orbit.modules.shipments.presentation.shipments.serializer import serialize_shipment


def register_get_shipment_by_id_endpoint(router: APIRouter, app_service: ShipmentsApplication) -> None:
    @router.get("/api/shipments/{shipment_id}")
    async def get_shipment_by_id(
        shipment_id: UUID,
        auth: AuthContext = Depends(require_permission(SHIPMENTS_READ)),
    ) -> Response:
        customer_id = None if SHIPMENTS_MANAGE in auth.permissions else auth.user_id
        res = await app_service.get_shipment_by_id(shipment_id, customer_id)
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=serialize_shipment(res.value))
