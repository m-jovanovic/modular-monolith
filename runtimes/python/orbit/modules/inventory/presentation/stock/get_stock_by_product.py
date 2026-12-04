from __future__ import annotations

from uuid import UUID

from fastapi import APIRouter, Response
from fastapi.responses import JSONResponse

from orbit.common.presentation import problem_response
from orbit.modules.inventory.application import InventoryApplication
from orbit.modules.inventory.presentation.stock.serializer import serialize_stock


def register_get_stock_by_product_endpoint(router: APIRouter, app_service: InventoryApplication) -> None:
    @router.get("/api/inventory/stock/{product_id}")
    async def get_stock_by_product(product_id: UUID) -> Response:
        res = await app_service.get_stock_by_product(product_id)
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=serialize_stock(res.value))
