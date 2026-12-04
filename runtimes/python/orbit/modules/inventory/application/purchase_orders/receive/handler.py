from orbit.common.application import Clock, Validator
from orbit.common.domain import Result
from orbit.modules.inventory.application.abstractions import InventoryUnitOfWork
from orbit.modules.inventory.application.purchase_orders.receive.command import ReceivePurchaseOrder
from orbit.modules.inventory.domain import InventoryErrors, StockRepository
from orbit.modules.inventory.domain.purchase_orders.purchase_order import (
    DISCONTINUED,
    NOT_FOUND,
    REFERENCE_CONFLICT,
    STOCK_LIMIT,
)
from orbit.modules.inventory.domain.purchase_orders.repository import PurchaseOrderRepository


class ReceivePurchaseOrderHandler:
    def __init__(self, orders: PurchaseOrderRepository, stock: StockRepository, clock: Clock, uow: InventoryUnitOfWork):
        self.orders = orders
        self.stock = stock
        self.clock = clock
        self.uow = uow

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
        await self.uow.save_changes()
        return Result.success()
