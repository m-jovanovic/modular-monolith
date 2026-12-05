from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from modular_monolith.common.application import AppException, Clock
from modular_monolith.common.domain import Result
from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.inventory.database.stock_repository import StockRepository
from modular_monolith.modules.inventory.domain import ReservationStatus
from modular_monolith.modules.shipments.contracts import ShipmentDispatchedIntegrationEvent


@dataclass(frozen=True)
class CommitDispatchedStockCommand:
    order_id: UUID
    shipment_number: str


class CommitDispatchedStockCommandHandler:
    def __init__(self, repo: StockRepository, clock: Clock, db: ModuleDatabase) -> None:
        self._repo = repo
        self._clock = clock
        self._db = db

    async def handle(self, command: CommitDispatchedStockCommand) -> Result[None]:
        reservation = await self._repo.get_reservation_by_order_id(command.order_id)
        if reservation is None or reservation.status != ReservationStatus.RESERVED:
            return Result.success()

        now = self._clock.now_utc()
        product_ids = sorted({line.product_id for line in reservation.lines})
        locked_items = await self._repo.get_by_product_ids_for_update(product_ids)

        if not reservation.mark_committed(now):
            return Result.success()

        self._repo.update_reservation(reservation)
        for line in reservation.lines:
            stock_item = locked_items.get(line.product_id)
            if stock_item is not None:
                movement = stock_item.commit_dispatch(line.quantity, command.shipment_number, now)
                self._repo.update_stock_item(stock_item)
                self._repo.insert_movement(movement)

        await self._db.save_changes()
        return Result.success()


class ShipmentDispatchedIntegrationEventHandler:
    def __init__(self, handler: CommitDispatchedStockCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: ShipmentDispatchedIntegrationEvent) -> None:
        res = await self._handler.handle(
            CommitDispatchedStockCommand(order_id=ev.order_id, shipment_number=ev.shipment_number)
        )
        if res.is_failure:
            raise AppException("CommitDispatchedStockCommand", res.error)
