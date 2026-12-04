from __future__ import annotations

from orbit.common.application import Clock, Validator
from orbit.common.domain import Result
from orbit.modules.inventory.application.abstractions.unit_of_work import InventoryUnitOfWork
from orbit.modules.inventory.application.stock.restock_item.command import RestockItemCommand
from orbit.modules.inventory.domain import InventoryErrors, StockRepository


class RestockItemCommandHandler:
    def __init__(self, repo: StockRepository, clock: Clock, uow: InventoryUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: RestockItemCommand) -> Result[None]:
        err = (
            Validator()
            .not_empty_uuid("ProductId", command.product_id)
            .greater_than("Quantity", command.quantity, 0)
            .max_length("Reference", command.reference, 250)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        item = await self._repo.get_by_product_id(command.product_id)
        if item is None:
            return Result.failure(InventoryErrors.stock_item_not_found(command.product_id))

        res = item.restock(command.quantity, command.reference, self._clock.now_utc())
        if res.is_failure:
            return Result.failure(res.error)

        self._repo.update_stock_item(item)
        self._repo.insert_movement(res.value)
        await self._uow.save_changes()
        return Result.success()
