from uuid import UUID

from orbit.common.application import Clock
from orbit.common.domain import Result
from orbit.modules.inventory.domain.purchase_orders.purchase_order import NOT_FOUND
from orbit.modules.inventory.domain.purchase_orders.repository import PurchaseOrderRepository


class CancelPurchaseOrderHandler:
    def __init__(self, orders: PurchaseOrderRepository, clock: Clock) -> None:
        self.orders = orders
        self.clock = clock

    async def handle(self, order_id: UUID) -> Result[None]:
        order = await self.orders.lock(order_id)
        if order is None:
            return Result.failure(NOT_FOUND)
        if order.status == "Cancelled":
            return Result.success()
        result = order.cancel(self.clock.now_utc())
        if result.is_success:
            await self.orders.update(order)
        return result
