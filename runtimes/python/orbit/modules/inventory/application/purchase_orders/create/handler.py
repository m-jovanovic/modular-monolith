from uuid import UUID, uuid4

from orbit.common.application import Clock, Validator
from orbit.common.domain import Result
from orbit.modules.inventory.application.purchase_orders.create.command import CreatePurchaseOrder
from orbit.modules.inventory.domain import InventoryErrors, StockRepository
from orbit.modules.inventory.domain.purchase_orders.purchase_order import DISCONTINUED, PurchaseOrder
from orbit.modules.inventory.domain.purchase_orders.repository import PurchaseOrderRepository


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
