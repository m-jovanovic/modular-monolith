from uuid import UUID

from fastapi import APIRouter, Depends, Response

from orbit.common.application import AuthContext
from orbit.common.presentation import no_content_response, problem_response, require_permission
from orbit.modules.inventory.application import InventoryApplication
from orbit.modules.inventory.presentation.permissions import INVENTORY_MODIFY


def register_cancel_purchase_order(router: APIRouter, service: InventoryApplication) -> None:
    @router.post("/api/inventory/purchase-orders/{id}/cancel", status_code=204)
    async def cancel_purchase_order(
        id: UUID, _auth: AuthContext = Depends(require_permission(INVENTORY_MODIFY))
    ) -> Response:
        result = await service.cancel_purchase_order(id)
        return problem_response(result.error) if result.is_failure else no_content_response()
