from uuid import UUID

from fastapi import APIRouter, Depends, Response
from pydantic import BaseModel, StrictInt

from orbit.common.application import AuthContext
from orbit.common.presentation import no_content_response, problem_response, require_permission
from orbit.modules.inventory.application import InventoryApplication
from orbit.modules.inventory.application.purchase_orders.receive.command import ReceivePurchaseOrder
from orbit.modules.inventory.presentation.permissions import INVENTORY_MODIFY


class ReceivePurchaseOrderRequest(BaseModel):
    receiptReference: str
    quantity: StrictInt


def register_receive_purchase_order(router: APIRouter, service: InventoryApplication) -> None:
    @router.post("/api/inventory/purchase-orders/{id}/receive", status_code=204)
    async def receive_purchase_order(
        id: UUID, body: ReceivePurchaseOrderRequest, _auth: AuthContext = Depends(require_permission(INVENTORY_MODIFY))
    ) -> Response:
        result = await service.receive_purchase_order(ReceivePurchaseOrder(id, body.quantity, body.receiptReference))
        return problem_response(result.error) if result.is_failure else no_content_response()
