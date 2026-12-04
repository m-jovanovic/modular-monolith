from __future__ import annotations

from orbit.common.application import Clock
from orbit.common.domain import Result
from orbit.modules.inventory.application.abstractions.unit_of_work import InventoryUnitOfWork
from orbit.modules.inventory.application.stock.mark_stock_discontinued.command import MarkStockDiscontinuedCommand
from orbit.modules.inventory.domain import StockRepository


class MarkStockDiscontinuedCommandHandler:
    def __init__(self, repo: StockRepository, clock: Clock, uow: InventoryUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: MarkStockDiscontinuedCommand) -> Result[None]:
        item = await self._repo.get_by_product_id(command.product_id)
        if item is None:
            return Result.success()
        item.mark_discontinued(self._clock.now_utc())
        self._repo.update_stock_item(item)
        await self._uow.save_changes()
        return Result.success()
