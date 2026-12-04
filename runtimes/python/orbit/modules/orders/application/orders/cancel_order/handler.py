from __future__ import annotations

from orbit.common.application import Clock, Validator
from orbit.common.domain import Result
from orbit.modules.orders.application.abstractions.unit_of_work import OrdersUnitOfWork
from orbit.modules.orders.application.orders.cancel_order.command import CancelOrderCommand
from orbit.modules.orders.domain import OrderErrors, OrderRepository


class CancelOrderCommandHandler:
    def __init__(self, repo: OrderRepository, clock: Clock, uow: OrdersUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: CancelOrderCommand) -> Result[None]:
        err = (
            Validator()
            .not_empty_uuid("OrderId", command.order_id)
            .max_length("Reason", command.reason, 500)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        order = await self._repo.get_by_id(command.order_id)
        if order is None or (command.customer_id is not None and command.customer_id != order.customer_id):
            return Result.failure(OrderErrors.not_found(command.order_id))

        res = order.cancel(command.reason, self._clock.now_utc())
        if res.is_failure:
            return res

        self._repo.update(order)
        await self._uow.save_changes()
        return Result.success()
