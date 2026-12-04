from __future__ import annotations

from orbit.common.application import Clock
from orbit.common.domain import Result
from orbit.modules.inventory.application.abstractions.unit_of_work import InventoryUnitOfWork
from orbit.modules.inventory.application.reservations.commit_dispatched_stock.command import (
    CommitDispatchedStockCommand,
)
from orbit.modules.inventory.domain import ReservationStatus, StockRepository


class CommitDispatchedStockCommandHandler:
    def __init__(self, repo: StockRepository, clock: Clock, uow: InventoryUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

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

        await self._uow.save_changes()
        return Result.success()
