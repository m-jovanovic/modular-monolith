from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from datetime import datetime
from uuid import UUID

from orbit.common.application import (
    Clock,
    DbQueryExecutor,
    EventBus,
    OrbitException,
    Validator,
)
from orbit.common.domain import Result
from orbit.modules.catalog.integration_events import (
    ProductDiscontinuedIntegrationEvent,
    ProductPublishedIntegrationEvent,
)
from orbit.modules.inventory.domain import (
    InventoryErrors,
    InventoryUnitOfWork,
    LowStockDetectedDomainEvent,
    OrderStockRejectedDomainEvent,
    OrderStockReservedDomainEvent,
    ReservationStatus,
    ReservedLineSnapshot,
    StockItem,
    StockRepository,
    StockReservation,
)
from orbit.modules.inventory.integration_events import (
    LowStockDetectedIntegrationEvent,
    OrderStockRejectedIntegrationEvent,
    OrderStockReservedIntegrationEvent,
    ReservedOrderLineContract,
)
from orbit.modules.orders.integration_events import (
    OrderCancelledIntegrationEvent,
    OrderPlacedIntegrationEvent,
)
from orbit.modules.shipments.integration_events import ShipmentDispatchedIntegrationEvent


@dataclass(frozen=True)
class StockItemResponse:
    id: UUID
    product_id: UUID
    sku: str
    product_name: str
    quantity_on_hand: int
    quantity_reserved: int
    available_quantity: int
    reorder_threshold: int
    is_low_stock: bool
    is_discontinued: bool
    updated_at_utc: datetime


@dataclass(frozen=True)
class StockMovementResponse:
    id: UUID
    product_id: UUID
    sku: str
    movement_type: str
    quantity_delta: int
    reference: str
    occurred_at_utc: datetime


@dataclass(frozen=True)
class ProvisionStockItemCommand:
    product_id: UUID
    sku: str
    product_name: str
    initial_quantity: int
    reorder_threshold: int


@dataclass(frozen=True)
class RestockItemCommand:
    product_id: UUID
    quantity: int
    reference: str


@dataclass(frozen=True)
class AdjustStockCommand:
    product_id: UUID
    quantity_delta: int
    reorder_threshold: int | None
    reason: str


@dataclass(frozen=True)
class ReserveOrderStockLine:
    product_id: UUID
    sku: str
    product_name: str
    quantity: int


@dataclass(frozen=True)
class ReserveOrderStockCommand:
    order_id: UUID
    order_number: str
    recipient_name: str
    shipping_street: str
    shipping_city: str
    shipping_country: str
    shipping_postal_code: str
    lines: tuple[ReserveOrderStockLine, ...]


@dataclass(frozen=True)
class ReleaseOrderStockCommand:
    order_id: UUID
    order_number: str


@dataclass(frozen=True)
class CommitDispatchedStockCommand:
    order_id: UUID
    shipment_number: str


@dataclass(frozen=True)
class MarkStockDiscontinuedCommand:
    product_id: UUID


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


class AdjustStockCommandHandler:
    def __init__(self, repo: StockRepository, clock: Clock, uow: InventoryUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: AdjustStockCommand) -> Result[None]:
        err = (
            Validator()
            .not_empty_uuid("ProductId", command.product_id)
            .not_empty("Reason", command.reason)
            .max_length("Reason", command.reason, 250)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        item = await self._repo.get_by_product_id(command.product_id)
        if item is None:
            return Result.failure(InventoryErrors.stock_item_not_found(command.product_id))

        res = item.adjust(
            command.quantity_delta,
            command.reorder_threshold,
            command.reason,
            self._clock.now_utc(),
        )
        if res.is_failure:
            return Result.failure(res.error)

        self._repo.update_stock_item(item)
        self._repo.insert_movement(res.value)
        await self._uow.save_changes()
        return Result.success()


class ReserveOrderStockCommandHandler:
    def __init__(self, repo: StockRepository, clock: Clock, uow: InventoryUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: ReserveOrderStockCommand) -> Result[None]:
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


class ReleaseOrderStockCommandHandler:
    def __init__(self, repo: StockRepository, clock: Clock, uow: InventoryUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: ReleaseOrderStockCommand) -> Result[None]:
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


class OrderStockReservedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: OrderStockReservedDomainEvent) -> None:
        lines = tuple(
            ReservedOrderLineContract(i.product_id, i.sku, i.product_name, i.quantity)
            for i in ev.reserved_items
        )
        await self._event_bus.publish(
            OrderStockReservedIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                order_id=ev.order_id,
                order_number=ev.order_number,
                recipient_name=ev.recipient_name,
                shipping_street=ev.shipping_street,
                shipping_city=ev.shipping_city,
                shipping_country=ev.shipping_country,
                shipping_postal_code=ev.shipping_postal_code,
                reserved_items=lines,
            )
        )


class OrderStockRejectedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: OrderStockRejectedDomainEvent) -> None:
        await self._event_bus.publish(
            OrderStockRejectedIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                order_id=ev.order_id,
                order_number=ev.order_number,
                reason=ev.reason,
            )
        )


class LowStockDetectedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: LowStockDetectedDomainEvent) -> None:
        await self._event_bus.publish(
            LowStockDetectedIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                product_id=ev.product_id,
                sku=ev.sku,
                product_name=ev.product_name,
                available_quantity=ev.available_quantity,
                reorder_threshold=ev.reorder_threshold,
            )
        )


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
            raise OrbitException("ProvisionStockItemCommand", res.error)


class ProductDiscontinuedIntegrationEventHandler:
    def __init__(self, handler: MarkStockDiscontinuedCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: ProductDiscontinuedIntegrationEvent) -> None:
        res = await self._handler.handle(MarkStockDiscontinuedCommand(product_id=ev.product_id))
        if res.is_failure:
            raise OrbitException("MarkStockDiscontinuedCommand", res.error)


class OrderPlacedIntegrationEventHandler:
    def __init__(self, handler: ReserveOrderStockCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: OrderPlacedIntegrationEvent) -> None:
        lines = tuple(
            ReserveOrderStockLine(i.product_id, i.sku, i.product_name, i.quantity)
            for i in ev.items
        )
        res = await self._handler.handle(
            ReserveOrderStockCommand(
                order_id=ev.order_id,
                order_number=ev.order_number,
                recipient_name=ev.customer_name,
                shipping_street=ev.shipping_street,
                shipping_city=ev.shipping_city,
                shipping_country=ev.shipping_country,
                shipping_postal_code=ev.shipping_postal_code,
                lines=lines,
            )
        )
        if res.is_failure:
            raise OrbitException("ReserveOrderStockCommand", res.error)


class OrderCancelledIntegrationEventHandler:
    def __init__(self, handler: ReleaseOrderStockCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: OrderCancelledIntegrationEvent) -> None:
        res = await self._handler.handle(
            ReleaseOrderStockCommand(order_id=ev.order_id, order_number=ev.order_number)
        )
        if res.is_failure:
            raise OrbitException("ReleaseOrderStockCommand", res.error)


class ShipmentDispatchedIntegrationEventHandler:
    def __init__(self, handler: CommitDispatchedStockCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: ShipmentDispatchedIntegrationEvent) -> None:
        res = await self._handler.handle(
            CommitDispatchedStockCommand(order_id=ev.order_id, shipment_number=ev.shipment_number)
        )
        if res.is_failure:
            raise OrbitException("CommitDispatchedStockCommand", res.error)


def _map_stock_row(r: dict[str, object]) -> StockItemResponse:
    return StockItemResponse(
        id=r["id"],  # type: ignore[arg-type]
        product_id=r["product_id"],  # type: ignore[arg-type]
        sku=str(r["sku"]),
        product_name=str(r["product_name"]),
        quantity_on_hand=int(r["quantity_on_hand"]),  # type: ignore[arg-type]
        quantity_reserved=int(r["quantity_reserved"]),  # type: ignore[arg-type]
        available_quantity=int(r["available_quantity"]),  # type: ignore[arg-type]
        reorder_threshold=int(r["reorder_threshold"]),  # type: ignore[arg-type]
        is_low_stock=bool(r["is_low_stock"]),
        is_discontinued=bool(r["is_discontinued"]),
        updated_at_utc=r["updated_at_utc"],  # type: ignore[arg-type]
    )


class GetStockItemsQueryHandler:
    _SQL = """
        SELECT
            s.id,
            s.product_id,
            s.sku,
            s.product_name,
            s.quantity_on_hand,
            s.quantity_reserved,
            (s.quantity_on_hand - s.quantity_reserved) AS available_quantity,
            s.reorder_threshold,
            (
                (s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold
                AND NOT s.is_discontinued
            ) AS is_low_stock,
            s.is_discontinued,
            s.updated_at_utc
        FROM inventory.stock_items s
        WHERE (NOT %s OR ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued))
        ORDER BY s.sku ASC
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, low_stock_only: bool = False) -> Result[list[StockItemResponse]]:
        rows = await self._db.fetch_all(self._SQL, (low_stock_only,))
        return Result.success([_map_stock_row(r) for r in rows])


class GetStockByProductQueryHandler:
    _SQL = """
        SELECT
            s.id,
            s.product_id,
            s.sku,
            s.product_name,
            s.quantity_on_hand,
            s.quantity_reserved,
            (s.quantity_on_hand - s.quantity_reserved) AS available_quantity,
            s.reorder_threshold,
            (
                (s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold
                AND NOT s.is_discontinued
            ) AS is_low_stock,
            s.is_discontinued,
            s.updated_at_utc
        FROM inventory.stock_items s
        WHERE s.product_id = %s
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, product_id: UUID) -> Result[StockItemResponse]:
        row = await self._db.fetch_one(self._SQL, (product_id,))
        if row is None:
            return Result.failure(InventoryErrors.stock_item_not_found(product_id))
        return Result.success(_map_stock_row(row))


class GetStockMovementsQueryHandler:
    _SQL = """
        SELECT
            m.id,
            m.product_id,
            m.sku,
            m.movement_type,
            m.quantity_delta,
            m.reference,
            m.occurred_at_utc
        FROM inventory.stock_movements m
        WHERE (%s::uuid IS NULL OR m.product_id = %s::uuid)
        ORDER BY m.occurred_at_utc DESC
        LIMIT %s
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, product_id: UUID | None = None, limit: int = 50) -> Result[list[StockMovementResponse]]:
        clamped_limit = min(200, max(1, limit))
        rows = await self._db.fetch_all(self._SQL, (product_id, product_id, clamped_limit))
        return Result.success(
            [
                StockMovementResponse(
                    id=r["id"],
                    product_id=r["product_id"],
                    sku=str(r["sku"]),
                    movement_type=str(r["movement_type"]),
                    quantity_delta=int(r["quantity_delta"]),
                    reference=str(r["reference"]),
                    occurred_at_utc=r["occurred_at_utc"],
                )
                for r in rows
            ]
        )


@dataclass(frozen=True)
class InventoryApplication:
    restock_item: Callable[[RestockItemCommand], Awaitable[Result[None]]]
    adjust_stock: Callable[[AdjustStockCommand], Awaitable[Result[None]]]
    get_stock_items: Callable[[bool], Awaitable[Result[list[StockItemResponse]]]]
    get_stock_by_product: Callable[[UUID], Awaitable[Result[StockItemResponse]]]
    get_stock_movements: Callable[[UUID | None, int], Awaitable[Result[list[StockMovementResponse]]]]
