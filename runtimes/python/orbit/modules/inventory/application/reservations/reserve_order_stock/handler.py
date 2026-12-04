from __future__ import annotations

from orbit.common.application import Clock
from orbit.common.domain import Result
from orbit.modules.inventory.application.abstractions.unit_of_work import InventoryUnitOfWork
from orbit.modules.inventory.application.reservations.reserve_order_stock.command import ReserveOrderStockCommand
from orbit.modules.inventory.domain import ReservedLineSnapshot, StockRepository, StockReservation


class ReserveOrderStockCommandHandler:
    def __init__(self, repo: StockRepository, clock: Clock, uow: InventoryUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: ReserveOrderStockCommand) -> Result[None]:
        await self._repo.lock_order(command.order_id)
        if await self._repo.is_order_cancelled(command.order_id):
            return Result.success()
        existing = await self._repo.get_reservation_by_order_id(command.order_id)
        if existing is not None:
            return Result.success()

        now = self._clock.now_utc()
        distinct_ids = sorted({line.product_id for line in command.lines})
        locked_items = await self._repo.get_by_product_ids_for_update(distinct_ids)

        shortages: list[str] = []
        for line in command.lines:
            stock_item = locked_items.get(line.product_id)
            if stock_item is None:
                shortages.append(f"SKU '{line.sku}' has not been provisioned in warehouse inventory.")
                continue
            if stock_item.available_quantity < line.quantity:
                shortages.append(
                    f"SKU '{line.sku}' requested {line.quantity} but only {stock_item.available_quantity} available."
                )

        if shortages:
            rejected = StockReservation.create_rejected(
                order_id=command.order_id,
                order_number=command.order_number,
                recipient_name=command.recipient_name,
                reason=" ".join(shortages),
                utc_now=now,
            )
            self._repo.insert_reservation(rejected)
            await self._uow.save_changes()
            return Result.success()

        reserved_snapshots: list[ReservedLineSnapshot] = []
        for line in command.lines:
            stock_item = locked_items[line.product_id]
            res = stock_item.reserve(line.quantity, command.order_number, now)
            if res.is_failure:
                return Result.failure(res.error)
            self._repo.update_stock_item(stock_item)
            self._repo.insert_movement(res.value)
            reserved_snapshots.append(
                ReservedLineSnapshot(
                    product_id=line.product_id,
                    sku=stock_item.sku,
                    product_name=stock_item.product_name,
                    quantity=line.quantity,
                )
            )

        reservation = StockReservation.create_reserved(
            customer_id=command.customer_id,
            order_id=command.order_id,
            order_number=command.order_number,
            recipient_name=command.recipient_name,
            shipping_street=command.shipping_street,
            shipping_city=command.shipping_city,
            shipping_country=command.shipping_country,
            shipping_postal_code=command.shipping_postal_code,
            items=reserved_snapshots,
            utc_now=now,
        )
        self._repo.insert_reservation(reservation)
        await self._uow.save_changes()
        return Result.success()
