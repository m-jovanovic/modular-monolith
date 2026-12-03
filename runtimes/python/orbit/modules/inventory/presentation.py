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
from orbit.modules.inventory.application import (
    AdjustStockCommand,
    InventoryApplication,
    RestockItemCommand,
    StockItemResponse,
    StockMovementResponse,
)


class RestockRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    quantity: int = 0
    reference: str | None = ""


class AdjustStockRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    quantityDelta: int = 0
    reorderThreshold: int | None = None
    reason: str = ""


def _serialize_stock(s: StockItemResponse) -> dict[str, Any]:
    return {
        "id": str(s.id),
        "productId": str(s.product_id),
        "sku": s.sku,
        "productName": s.product_name,
        "quantityOnHand": s.quantity_on_hand,
        "quantityReserved": s.quantity_reserved,
        "availableQuantity": s.available_quantity,
        "reorderThreshold": s.reorder_threshold,
        "isLowStock": s.is_low_stock,
        "isDiscontinued": s.is_discontinued,
        "updatedAtUtc": format_utc(s.updated_at_utc),
    }


def _serialize_movement(m: StockMovementResponse) -> dict[str, Any]:
    return {
        "id": str(m.id),
        "productId": str(m.product_id),
        "sku": m.sku,
        "movementType": m.movement_type,
        "quantityDelta": m.quantity_delta,
        "reference": m.reference,
        "occurredAtUtc": format_utc(m.occurred_at_utc),
    }


def create_inventory_router(app_service: InventoryApplication) -> APIRouter:
    router = APIRouter(tags=["Inventory"])

    @router.get("/api/inventory/stock")
    async def get_stock_items(lowStockOnly: bool = False) -> Response:
        res = await app_service.get_stock_items(lowStockOnly)
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=[_serialize_stock(s) for s in res.value])

    @router.get("/api/inventory/stock/{product_id}")
    async def get_stock_by_product(product_id: UUID) -> Response:
        res = await app_service.get_stock_by_product(product_id)
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=_serialize_stock(res.value))

    @router.post("/api/inventory/stock/{product_id}/restock", status_code=204)
    async def restock_item(
        product_id: UUID,
        body: RestockRequest,
        _auth: AuthContext = Depends(require_permission("inventory:modify")),
    ) -> Response:
        res = await app_service.restock_item(
            RestockItemCommand(
                product_id=product_id,
                quantity=body.quantity,
                reference=body.reference or "",
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()

    @router.put("/api/inventory/stock/{product_id}/adjust", status_code=204)
    async def adjust_stock(
        product_id: UUID,
        body: AdjustStockRequest,
        _auth: AuthContext = Depends(require_permission("inventory:modify")),
    ) -> Response:
        res = await app_service.adjust_stock(
            AdjustStockCommand(
                product_id=product_id,
                quantity_delta=body.quantityDelta,
                reorder_threshold=body.reorderThreshold,
                reason=body.reason,
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()

    @router.get("/api/inventory/movements")
    async def get_stock_movements(
        productId: UUID | None = None,
        limit: int = 50,
        _auth: AuthContext = Depends(require_permission("inventory:read")),
    ) -> Response:
        res = await app_service.get_stock_movements(productId, limit)
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=[_serialize_movement(m) for m in res.value])

    return router
