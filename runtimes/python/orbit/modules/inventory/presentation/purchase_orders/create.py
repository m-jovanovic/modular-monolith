from uuid import UUID

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, StrictInt

from orbit.common.application import AuthContext
from orbit.common.presentation import problem_response, require_permission
from orbit.modules.inventory.application import InventoryApplication
from orbit.modules.inventory.application.purchase_orders.create.command import CreatePurchaseOrder
from orbit.modules.inventory.presentation.permissions import INVENTORY_MODIFY


class CreatePurchaseOrderRequest(BaseModel):
    productId: UUID
    supplier: str
    quantity: StrictInt


def register_create_purchase_order(router: APIRouter, service: InventoryApplication) -> None:
    @router.post("/api/inventory/purchase-orders", status_code=201)
    async def create_purchase_order(
        body: CreatePurchaseOrderRequest, _auth: AuthContext = Depends(require_permission(INVENTORY_MODIFY))
    ) -> Response:
        result = await service.create_purchase_order(CreatePurchaseOrder(body.productId, body.supplier, body.quantity))
        if result.is_failure:
            return problem_response(result.error)
        return JSONResponse(status_code=201, content={"purchaseOrderId": str(result.value)})
