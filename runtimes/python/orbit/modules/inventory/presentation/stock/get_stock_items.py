from __future__ import annotations

from fastapi import APIRouter, Response
from fastapi.responses import JSONResponse

from orbit.common.presentation import problem_response
from orbit.modules.inventory.application import InventoryApplication
from orbit.modules.inventory.presentation.stock.serializer import serialize_stock


def register_get_stock_items_endpoint(router: APIRouter, app_service: InventoryApplication) -> None:
    @router.get("/api/inventory/stock")
    async def get_stock_items(lowStockOnly: bool = False) -> Response:
        res = await app_service.get_stock_items(lowStockOnly)
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=[serialize_stock(s) for s in res.value])
