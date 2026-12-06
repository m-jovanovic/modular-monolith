from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID, uuid4

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, StrictInt

from modular_monolith.common.application import AuthContext, Clock, Validator
from modular_monolith.common.domain import Result
from modular_monolith.common.presentation import problem_response, require_permission
from modular_monolith.modules.inventory.database.purchase_order_repository import PurchaseOrderRepository
from modular_monolith.modules.inventory.database.stock_repository import StockRepository
from modular_monolith.modules.inventory.domain import InventoryErrors
from modular_monolith.modules.inventory.domain.purchase_orders.purchase_order import DISCONTINUED, PurchaseOrder
from modular_monolith.modules.inventory.features.permissions import INVENTORY_MODIFY


@dataclass(frozen=True)
class CreatePurchaseOrder:
    product_id: UUID
    supplier: str
    quantity: int


class CreatePurchaseOrderHandler:
    def __init__(self, orders: PurchaseOrderRepository, stock: StockRepository, clock: Clock) -> None:
        self.orders = orders
        self.stock = stock
        self.clock = clock

    async def handle(self, cmd: CreatePurchaseOrder) -> Result[UUID]:
        supplier = cmd.supplier.strip()
        err = (
            Validator()
            .not_empty_uuid("ProductId", cmd.product_id)
            .not_empty("Supplier", supplier)
            .max_length("Supplier", supplier, 120)
            .greater_than("Quantity", cmd.quantity, 0)
            .less_than_or_equal("Quantity", cmd.quantity, 1_000_000)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)
        items = await self.stock.get_by_product_ids_for_update([cmd.product_id])
        item = items.get(cmd.product_id)
        if item is None:
            return Result.failure(InventoryErrors.stock_item_not_found(cmd.product_id))
        if item.is_discontinued:
            return Result.failure(DISCONTINUED)
        now = self.clock.now_utc()
        order = PurchaseOrder(uuid4(), cmd.product_id, supplier, cmd.quantity, 0, "Open", now, now)
        await self.orders.insert(order)
        return Result.success(order.id)


class CreatePurchaseOrderRequest(BaseModel):
    productId: UUID
    supplier: str
    quantity: StrictInt


def register_create_purchase_order(
    router: APIRouter, handler: Callable[[CreatePurchaseOrder], Awaitable[Result[UUID]]]
) -> None:
    @router.post("/api/inventory/purchase-orders", status_code=201)
    async def create_purchase_order(
        body: CreatePurchaseOrderRequest, _auth: AuthContext = Depends(require_permission(INVENTORY_MODIFY))
    ) -> Response:
        result = await handler(CreatePurchaseOrder(body.productId, body.supplier, body.quantity))
        if result.is_failure:
            return problem_response(result.error)
        return JSONResponse(status_code=201, content={"purchaseOrderId": str(result.value)})
