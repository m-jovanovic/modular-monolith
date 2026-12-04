from __future__ import annotations

from uuid import UUID

from fastapi import APIRouter, Depends, Response
from pydantic import BaseModel, ConfigDict

from orbit.common.application import AuthContext
from orbit.common.presentation import no_content_response, problem_response, require_permission
from orbit.modules.inventory.application import InventoryApplication, RestockItemCommand
from orbit.modules.inventory.presentation.permissions import INVENTORY_MODIFY


class RestockRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    quantity: int = 0
    reference: str | None = ""


def register_restock_item_endpoint(router: APIRouter, app_service: InventoryApplication) -> None:
    @router.post("/api/inventory/stock/{product_id}/restock", status_code=204)
    async def restock_item(
        product_id: UUID,
        body: RestockRequest,
        _auth: AuthContext = Depends(require_permission(INVENTORY_MODIFY)),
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
