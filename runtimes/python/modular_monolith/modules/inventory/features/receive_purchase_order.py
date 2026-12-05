from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from fastapi import APIRouter, Depends, Response
from pydantic import BaseModel, StrictInt

from modular_monolith.common.application import AuthContext, Clock, Validator
from modular_monolith.common.domain import Result
from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.common.presentation import no_content_response, problem_response, require_permission
from modular_monolith.modules.inventory.database.purchase_order_repository import PurchaseOrderRepository
from modular_monolith.modules.inventory.database.stock_repository import StockRepository
from modular_monolith.modules.inventory.domain import InventoryErrors
from modular_monolith.modules.inventory.domain.purchase_orders.purchase_order import (
    DISCONTINUED,
    NOT_FOUND,
    REFERENCE_CONFLICT,
    STOCK_LIMIT,
)
from modular_monolith.modules.inventory.features.permissions import INVENTORY_MODIFY


@dataclass(frozen=True)
class ReceivePurchaseOrder:
    order_id: UUID
    quantity: int
    receipt_reference: str


class ReceivePurchaseOrderHandler:
    def __init__(self, orders: PurchaseOrderRepository, stock: StockRepository, clock: Clock, db: ModuleDatabase):
        self.orders = orders
        self.stock = stock
        self.clock = clock
        self.db = db

    async def handle(self, cmd: ReceivePurchaseOrder) -> Result[None]:
        reference = cmd.receipt_reference.strip()
        err = (
            Validator()
            .not_empty("ReceiptReference", reference)
            .max_length("ReceiptReference", reference, 100)
            .greater_than("Quantity", cmd.quantity, 0)
            .less_than_or_equal("Quantity", cmd.quantity, 1_000_000)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)
        order = await self.orders.lock(cmd.order_id)
        if order is None:
            return Result.failure(NOT_FOUND)
        prior = await self.orders.get_receipt(order.id, reference)
        if prior is not None:
            return Result.success() if prior == cmd.quantity else Result.failure(REFERENCE_CONFLICT)
        now = self.clock.now_utc()
        result = order.receive(cmd.quantity, now)
        if result.is_failure:
            return result
        items = await self.stock.get_by_product_ids_for_update([order.product_id])
        item = items.get(order.product_id)
        if item is None:
            return Result.failure(InventoryErrors.stock_item_not_found(order.product_id))
        if item.is_discontinued:
            return Result.failure(DISCONTINUED)
        if item.quantity_on_hand > 2_147_483_647 - cmd.quantity:
            return Result.failure(STOCK_LIMIT)
        movement = item.restock(cmd.quantity, reference, now)
        if movement.is_failure:
            return Result.failure(movement.error)

        self.stock.update_stock_item(item)
        self.stock.insert_movement(movement.value)
        await self.orders.update(order)
        await self.orders.record_receipt(order.id, reference, cmd.quantity)
        await self.db.save_changes()
        return Result.success()


class ReceivePurchaseOrderRequest(BaseModel):
    receiptReference: str
    quantity: StrictInt


def register_receive_purchase_order(
    router: APIRouter, handler: Callable[[ReceivePurchaseOrder], Awaitable[Result[None]]]
) -> None:
    @router.post("/api/inventory/purchase-orders/{id}/receive", status_code=204)
    async def receive_purchase_order(
        id: UUID, body: ReceivePurchaseOrderRequest, _auth: AuthContext = Depends(require_permission(INVENTORY_MODIFY))
    ) -> Response:
        result = await handler(ReceivePurchaseOrder(id, body.quantity, body.receiptReference))
        return problem_response(result.error) if result.is_failure else no_content_response()
