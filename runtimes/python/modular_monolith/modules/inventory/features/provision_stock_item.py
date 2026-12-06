from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from modular_monolith.common.application import AppException, Clock
from modular_monolith.common.domain import Result
from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.catalog.contracts import ProductPublishedIntegrationEvent
from modular_monolith.modules.inventory.database.stock_repository import StockRepository
from modular_monolith.modules.inventory.domain import StockItem


@dataclass(frozen=True)
class ProvisionStockItemCommand:
    product_id: UUID
    sku: str
    product_name: str
    initial_quantity: int
    reorder_threshold: int


class ProvisionStockItemCommandHandler:
    def __init__(self, repo: StockRepository, clock: Clock, db: ModuleDatabase) -> None:
        self._repo = repo
        self._clock = clock
        self._db = db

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
        await self._db.save_changes()
        return Result.success()


class ProductPublishedIntegrationEventHandler:
    def __init__(self, handler: ProvisionStockItemCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: ProductPublishedIntegrationEvent) -> None:
        res = await self._handler.handle(
            ProvisionStockItemCommand(
                product_id=ev.product_id,
                sku=ev.sku,
                product_name=ev.name,
                initial_quantity=ev.initial_stock_quantity,
                reorder_threshold=ev.reorder_threshold,
            )
        )
        if res.is_failure:
            raise AppException("ProvisionStockItemCommand", res.error)
