from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from orbit.common.application import Clock, OrbitException
from orbit.common.domain import Result
from orbit.common.infrastructure import ModuleDatabase
from orbit.modules.catalog.contracts import ProductDiscontinuedIntegrationEvent
from orbit.modules.inventory.database.stock_repository import StockRepository


@dataclass(frozen=True)
class MarkStockDiscontinuedCommand:
    product_id: UUID


class MarkStockDiscontinuedCommandHandler:
    def __init__(self, repo: StockRepository, clock: Clock, db: ModuleDatabase) -> None:
        self._repo = repo
        self._clock = clock
        self._db = db

    async def handle(self, command: MarkStockDiscontinuedCommand) -> Result[None]:
        item = await self._repo.get_by_product_id(command.product_id)
        if item is None:
            return Result.success()
        item.mark_discontinued(self._clock.now_utc())
        self._repo.update_stock_item(item)
        await self._db.save_changes()
        return Result.success()


class ProductDiscontinuedIntegrationEventHandler:
    def __init__(self, handler: MarkStockDiscontinuedCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: ProductDiscontinuedIntegrationEvent) -> None:
        res = await self._handler.handle(MarkStockDiscontinuedCommand(product_id=ev.product_id))
        if res.is_failure:
            raise OrbitException("MarkStockDiscontinuedCommand", res.error)
