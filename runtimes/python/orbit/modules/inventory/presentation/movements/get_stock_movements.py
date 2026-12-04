from __future__ import annotations

from uuid import UUID

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse

from orbit.common.application import AuthContext
from orbit.common.presentation import problem_response, require_permission
from orbit.modules.inventory.application import InventoryApplication
from orbit.modules.inventory.presentation.movements.serializer import serialize_movement
from orbit.modules.inventory.presentation.permissions import INVENTORY_READ


def register_get_stock_movements_endpoint(router: APIRouter, app_service: InventoryApplication) -> None:
    @router.get("/api/inventory/movements")
    async def get_stock_movements(
        productId: UUID | None = None,
        limit: int = 50,
        _auth: AuthContext = Depends(require_permission(INVENTORY_READ)),
    ) -> Response:
        res = await app_service.get_stock_movements(productId, limit)
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=[serialize_movement(m) for m in res.value])
