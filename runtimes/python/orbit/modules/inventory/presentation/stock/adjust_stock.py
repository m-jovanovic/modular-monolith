from __future__ import annotations

from uuid import UUID

from fastapi import APIRouter, Depends, Response
from pydantic import BaseModel, ConfigDict

from orbit.common.application import AuthContext
from orbit.common.presentation import no_content_response, problem_response, require_permission
from orbit.modules.inventory.application import AdjustStockCommand, InventoryApplication
from orbit.modules.inventory.presentation.permissions import INVENTORY_MODIFY


class AdjustStockRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    quantityDelta: int = 0
    reorderThreshold: int | None = None
    reason: str = ""


def register_adjust_stock_endpoint(router: APIRouter, app_service: InventoryApplication) -> None:
    @router.put("/api/inventory/stock/{product_id}/adjust", status_code=204)
    async def adjust_stock(
        product_id: UUID,
        body: AdjustStockRequest,
        _auth: AuthContext = Depends(require_permission(INVENTORY_MODIFY)),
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
