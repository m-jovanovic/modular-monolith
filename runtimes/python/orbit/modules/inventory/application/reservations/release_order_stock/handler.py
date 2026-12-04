from __future__ import annotations

from orbit.common.application import Clock
from orbit.common.domain import Result
from orbit.modules.inventory.application.abstractions.unit_of_work import InventoryUnitOfWork
from orbit.modules.inventory.application.reservations.release_order_stock.command import ReleaseOrderStockCommand
from orbit.modules.inventory.domain import ReservationStatus, StockRepository


class ReleaseOrderStockCommandHandler:
    def __init__(self, repo: StockRepository, clock: Clock, uow: InventoryUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: ReleaseOrderStockCommand) -> Result[None]:
        await self._repo.lock_order(command.order_id)
        await self._repo.record_cancellation(command.order_id)
        reservation = await self._repo.get_reservation_by_order_id(command.order_id)
        if reservation is None or reservation.status != ReservationStatus.RESERVED:
            return Result.success()

        now = self._clock.now_utc()
        product_ids = sorted({line.product_id for line in reservation.lines})
        locked_items = await self._repo.get_by_product_ids_for_update(product_ids)

        if not reservation.mark_released(now):
            return Result.success()

        self._repo.update_reservation(reservation)
        for line in reservation.lines:
            stock_item = locked_items.get(line.product_id)
            if stock_item is not None:
                movement = stock_item.release_reservation(line.quantity, command.order_number, now)
                self._repo.update_stock_item(stock_item)
                self._repo.insert_movement(movement)

        await self._uow.save_changes()
        return Result.success()
