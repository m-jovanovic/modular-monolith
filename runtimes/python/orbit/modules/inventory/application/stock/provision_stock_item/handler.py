from __future__ import annotations

from orbit.common.application import Clock
from orbit.common.domain import Result
from orbit.modules.inventory.application.abstractions.unit_of_work import InventoryUnitOfWork
from orbit.modules.inventory.application.stock.provision_stock_item.command import ProvisionStockItemCommand
from orbit.modules.inventory.domain import StockItem, StockRepository


class ProvisionStockItemCommandHandler:
    def __init__(self, repo: StockRepository, clock: Clock, uow: InventoryUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: ProvisionStockItemCommand) -> Result[None]:
        existing = await self._repo.get_by_product_id(command.product_id)
        if existing is not None:
            return Result.success()

        item, movement = StockItem.provision(
            product_id=command.product_id,
            sku=command.sku,
            product_name=command.product_name,
            initial_quantity=command.initial_quantity,
            reorder_threshold=command.reorder_threshold,
            utc_now=self._clock.now_utc(),
        )
        self._repo.insert_stock_item(item)
        if movement is not None:
            self._repo.insert_movement(movement)
        await self._uow.save_changes()
        return Result.success()
