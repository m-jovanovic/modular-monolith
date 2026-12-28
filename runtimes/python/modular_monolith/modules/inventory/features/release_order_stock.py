from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from modular_monolith.common.domain import Result
from modular_monolith.common.kernel import AppException, Clock
from modular_monolith.modules.inventory.database.inventory_db import InventoryDb
from modular_monolith.modules.inventory.domain import ReservationStatus
from modular_monolith.modules.shipments.contracts import OrderCancellationAcceptedIntegrationEvent


@dataclass(frozen=True)
class ReleaseOrderStockCommand:
    order_id: UUID
    order_number: str


class ReleaseOrderStockCommandHandler:
    def __init__(self, clock: Clock, db: InventoryDb) -> None:
        self._clock = clock
        self._db = db

    async def handle(self, command: ReleaseOrderStockCommand) -> Result[None]:
        await self._db.lock_order(command.order_id)
        await self._db.record_cancellation(command.order_id)
        reservation = await self._db.get_reservation_by_order_id(command.order_id)
        if reservation is None or reservation.status != ReservationStatus.RESERVED:
            return Result.success()

        now = self._clock()
        product_ids = sorted({line.product_id for line in reservation.lines})
        locked_items = await self._db.get_by_product_ids_for_update(product_ids)

        reservation.mark_released(now)
        self._db.update_reservation(reservation)
        for line in reservation.lines:
            stock_item = locked_items.get(line.product_id)
            if stock_item is None:
                raise RuntimeError(f"Reservation {reservation.id} references missing stock for {line.product_id}")
            movement = stock_item.release_reservation(line.quantity, command.order_number, now)
            self._db.update_stock_item(stock_item)
            self._db.insert_movement(movement)

        await self._db.save_changes()
        return Result.success()


class OrderCancellationAcceptedIntegrationEventHandler:
    def __init__(self, handler: ReleaseOrderStockCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: OrderCancellationAcceptedIntegrationEvent) -> None:
        res = await self._handler.handle(ReleaseOrderStockCommand(order_id=ev.order_id, order_number=ev.order_number))
        if res.is_failure:
            raise AppException("ReleaseOrderStockCommand", res.error)
