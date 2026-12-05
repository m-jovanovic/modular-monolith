from collections.abc import Awaitable, Callable
from uuid import UUID

from fastapi import APIRouter, Depends, Response

from modular_monolith.common.application import AuthContext, Clock
from modular_monolith.common.domain import Result
from modular_monolith.common.presentation import no_content_response, problem_response, require_permission
from modular_monolith.modules.inventory.database.purchase_order_repository import PurchaseOrderRepository
from modular_monolith.modules.inventory.domain.purchase_orders.purchase_order import NOT_FOUND
from modular_monolith.modules.inventory.features.permissions import INVENTORY_MODIFY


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


def register_cancel_purchase_order(router: APIRouter, handler: Callable[[UUID], Awaitable[Result[None]]]) -> None:
    @router.post("/api/inventory/purchase-orders/{id}/cancel", status_code=204)
    async def cancel_purchase_order(
        id: UUID, _auth: AuthContext = Depends(require_permission(INVENTORY_MODIFY))
    ) -> Response:
        result = await handler(id)
        return problem_response(result.error) if result.is_failure else no_content_response()
