from fastapi import APIRouter, Depends

from orbit.common.application import AuthContext
from orbit.common.presentation import require_permission
from orbit.modules.inventory.application import InventoryApplication
from orbit.modules.inventory.application.purchase_orders.list_orders.response import PurchaseOrderResponse
from orbit.modules.inventory.presentation.permissions import INVENTORY_MODIFY


def register_list_purchase_orders(router: APIRouter, service: InventoryApplication) -> None:
    @router.get("/api/inventory/purchase-orders")
    async def list_purchase_orders(
        _auth: AuthContext = Depends(require_permission(INVENTORY_MODIFY)),
    ) -> list[PurchaseOrderResponse]:
        return await service.list_purchase_orders()
