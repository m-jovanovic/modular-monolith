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
from orbit.modules.inventory.integration_events import OrderStockReservedIntegrationEvent
from orbit.modules.orders.integration_events import OrderCancelledIntegrationEvent
from orbit.modules.shipments.domain import (
    Shipment,
    ShipmentDeliveredDomainEvent,
    ShipmentDispatchedDomainEvent,
    ShipmentErrors,
    ShipmentItemInput,
    ShipmentRepository,
    ShipmentsUnitOfWork,
)
from orbit.modules.shipments.integration_events import (
    ShipmentDeliveredIntegrationEvent,
    ShipmentDispatchedIntegrationEvent,
)


@dataclass(frozen=True)
class ShipmentItemResponse:
    id: UUID
    product_id: UUID
    sku: str
    product_name: str
    quantity: int


@dataclass(frozen=True)
class ShipmentResponse:
    id: UUID
    shipment_number: str
    order_id: UUID
    order_number: str
    recipient_name: str
    shipping_street: str
    shipping_city: str
    shipping_country: str
    shipping_postal_code: str
    status: str
    carrier: str | None
    tracking_code: str | None
    created_at_utc: datetime
    dispatched_at_utc: datetime | None
    delivered_at_utc: datetime | None
    items: list[ShipmentItemResponse]


@dataclass(frozen=True)
class CreateShipmentForOrderCommand:
    order_id: UUID
    order_number: str
    recipient_name: str
    shipping_street: str
    shipping_city: str
    shipping_country: str
    shipping_postal_code: str
    items: tuple[ShipmentItemInput, ...]


@dataclass(frozen=True)
class DispatchShipmentCommand:
    shipment_id: UUID
    carrier: str
    tracking_code: str | None


class CreateShipmentForOrderCommandHandler:
    def __init__(self, repo: ShipmentRepository, clock: Clock, uow: ShipmentsUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: CreateShipmentForOrderCommand) -> Result[UUID]:
        existing = await self._repo.get_by_order_id(command.order_id)
        if existing is not None:
            return Result.success(existing.id)

        shipment = Shipment.create(
            order_id=command.order_id,
            order_number=command.order_number,
            recipient_name=command.recipient_name,
            shipping_street=command.shipping_street,
            shipping_city=command.shipping_city,
            shipping_country=command.shipping_country,
            shipping_postal_code=command.shipping_postal_code,
            items=command.items,
            utc_now=self._clock.now_utc(),
        )
        self._repo.insert(shipment)
        await self._uow.save_changes()
        return Result.success(shipment.id)


class StartShipmentPickingCommandHandler:
    def __init__(self, repo: ShipmentRepository, clock: Clock, uow: ShipmentsUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, shipment_id: UUID) -> Result[None]:
        err = Validator().not_empty_uuid("ShipmentId", shipment_id).build_error()
        if err is not None:
            return Result.failure(err)

        shipment = await self._repo.get_by_id(shipment_id)
        if shipment is None:
            return Result.failure(ShipmentErrors.not_found(shipment_id))

        res = shipment.start_picking(self._clock.now_utc())
        if res.is_failure:
            return res

        self._repo.update(shipment)
        await self._uow.save_changes()
        return Result.success()


class MarkShipmentPackedCommandHandler:
    def __init__(self, repo: ShipmentRepository, clock: Clock, uow: ShipmentsUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, shipment_id: UUID) -> Result[None]:
        err = Validator().not_empty_uuid("ShipmentId", shipment_id).build_error()
        if err is not None:
            return Result.failure(err)

        shipment = await self._repo.get_by_id(shipment_id)
        if shipment is None:
            return Result.failure(ShipmentErrors.not_found(shipment_id))

        res = shipment.mark_packed(self._clock.now_utc())
        if res.is_failure:
            return res

        self._repo.update(shipment)
        await self._uow.save_changes()
        return Result.success()


class DispatchShipmentCommandHandler:
    def __init__(self, repo: ShipmentRepository, clock: Clock, uow: ShipmentsUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: DispatchShipmentCommand) -> Result[None]:
        err = (
            Validator()
            .not_empty_uuid("ShipmentId", command.shipment_id)
            .not_empty("Carrier", command.carrier)
            .max_length("Carrier", command.carrier, 80)
            .max_length("TrackingCode", command.tracking_code, 80)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        shipment = await self._repo.get_by_id(command.shipment_id)
        if shipment is None:
            return Result.failure(ShipmentErrors.not_found(command.shipment_id))

        res = shipment.dispatch(command.carrier, command.tracking_code, self._clock.now_utc())
        if res.is_failure:
            return res

        self._repo.update(shipment)
        await self._uow.save_changes()
        return Result.success()


class ConfirmShipmentDeliveryCommandHandler:
    def __init__(self, repo: ShipmentRepository, clock: Clock, uow: ShipmentsUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, shipment_id: UUID) -> Result[None]:
        err = Validator().not_empty_uuid("ShipmentId", shipment_id).build_error()
        if err is not None:
            return Result.failure(err)

        shipment = await self._repo.get_by_id(shipment_id)
        if shipment is None:
            return Result.failure(ShipmentErrors.not_found(shipment_id))

        res = shipment.confirm_delivery(self._clock.now_utc())
        if res.is_failure:
            return res

        self._repo.update(shipment)
        await self._uow.save_changes()
        return Result.success()


class CancelShipmentByOrderCommandHandler:
    def __init__(self, repo: ShipmentRepository, clock: Clock, uow: ShipmentsUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, order_id: UUID) -> Result[None]:
        shipment = await self._repo.get_by_order_id(order_id)
        if shipment is None:
            return Result.success()

        res = shipment.cancel_before_dispatch(self._clock.now_utc())
        if res.is_failure:
            return Result.success()

        self._repo.update(shipment)
        await self._uow.save_changes()
        return Result.success()


class ShipmentDispatchedDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: ShipmentDispatchedDomainEvent) -> None:
        await self._event_bus.publish(
            ShipmentDispatchedIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                shipment_id=ev.shipment_id,
                shipment_number=ev.shipment_number,
                order_id=ev.order_id,
                carrier=ev.carrier,
                tracking_code=ev.tracking_code,
            )
        )


class ShipmentDeliveredDomainEventHandler:
    def __init__(self, event_bus: EventBus) -> None:
        self._event_bus = event_bus

    async def handle(self, ev: ShipmentDeliveredDomainEvent) -> None:
        await self._event_bus.publish(
            ShipmentDeliveredIntegrationEvent(
                id=ev.id,
                occurred_on_utc=ev.occurred_on_utc,
                shipment_id=ev.shipment_id,
                shipment_number=ev.shipment_number,
                order_id=ev.order_id,
                delivered_at_utc=ev.delivered_at_utc,
            )
        )


class OrderStockReservedIntegrationEventHandler:
    def __init__(self, handler: CreateShipmentForOrderCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: OrderStockReservedIntegrationEvent) -> None:
        items = tuple(
            ShipmentItemInput(i.product_id, i.sku, i.product_name, i.quantity)
            for i in ev.reserved_items
        )
        res = await self._handler.handle(
            CreateShipmentForOrderCommand(
                order_id=ev.order_id,
                order_number=ev.order_number,
                recipient_name=ev.recipient_name,
                shipping_street=ev.shipping_street,
                shipping_city=ev.shipping_city,
                shipping_country=ev.shipping_country,
                shipping_postal_code=ev.shipping_postal_code,
                items=items,
            )
        )
        if res.is_failure:
            raise OrbitException("CreateShipmentForOrderCommand", res.error)


class OrderCancelledIntegrationEventHandler:
    def __init__(self, handler: CancelShipmentByOrderCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: OrderCancelledIntegrationEvent) -> None:
        res = await self._handler.handle(ev.order_id)
        if res.is_failure:
            raise OrbitException("CancelShipmentByOrderCommand", res.error)


def _map_shipment_head(h: dict[str, object], items: list[ShipmentItemResponse]) -> ShipmentResponse:
    return ShipmentResponse(
        id=h["id"],  # type: ignore[arg-type]
        shipment_number=str(h["shipment_number"]),
        order_id=h["order_id"],  # type: ignore[arg-type]
        order_number=str(h["order_number"]),
        recipient_name=str(h["recipient_name"]),
        shipping_street=str(h["shipping_street"]),
        shipping_city=str(h["shipping_city"]),
        shipping_country=str(h["shipping_country"]),
        shipping_postal_code=str(h["shipping_postal_code"]),
        status=str(h["status"]),
        carrier=str(h["carrier"]) if h["carrier"] is not None else None,
        tracking_code=str(h["tracking_code"]) if h["tracking_code"] is not None else None,
        created_at_utc=h["created_at_utc"],  # type: ignore[arg-type]
        dispatched_at_utc=h["dispatched_at_utc"],  # type: ignore[arg-type]
        delivered_at_utc=h["delivered_at_utc"],  # type: ignore[arg-type]
        items=items,
    )


class GetShipmentsQueryHandler:
    _HEADS_SQL = """
        SELECT
            s.id,
            s.shipment_number,
            s.order_id,
            s.order_number,
            s.recipient_name,
            s.shipping_street,
            s.shipping_city,
            s.shipping_country,
            s.shipping_postal_code,
            s.status,
            s.carrier,
            s.tracking_code,
            s.created_at_utc,
            s.dispatched_at_utc,
            s.delivered_at_utc
        FROM shipments.shipments s
        WHERE (%s::text IS NULL OR s.status = %s::text)
        ORDER BY s.created_at_utc DESC
        LIMIT 100
    """
    _ITEMS_SQL = """
        SELECT
            si.shipment_id,
            si.id,
            si.product_id,
            si.sku,
            si.product_name,
            si.quantity
        FROM shipments.shipment_items si
        WHERE si.shipment_id = ANY(%s)
        ORDER BY si.sku ASC
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, status: str | None = None) -> Result[list[ShipmentResponse]]:
        clean_status = status.strip() if status and status.strip() else None
        heads = await self._db.fetch_all(self._HEADS_SQL, (clean_status, clean_status))
        if not heads:
            return Result.success([])

        shipment_ids = [h["id"] for h in heads]
        item_rows = await self._db.fetch_all(self._ITEMS_SQL, (shipment_ids,))
        items_by_shipment: dict[UUID, list[ShipmentItemResponse]] = {}
        for r in item_rows:
            items_by_shipment.setdefault(r["shipment_id"], []).append(
                ShipmentItemResponse(
                    id=r["id"],
                    product_id=r["product_id"],
                    sku=str(r["sku"]),
                    product_name=str(r["product_name"]),
                    quantity=int(r["quantity"]),
                )
            )
        return Result.success([_map_shipment_head(h, items_by_shipment.get(h["id"], [])) for h in heads])


class GetShipmentByIdQueryHandler:
    _HEAD_SQL = """
        SELECT
            s.id,
            s.shipment_number,
            s.order_id,
            s.order_number,
            s.recipient_name,
            s.shipping_street,
            s.shipping_city,
            s.shipping_country,
            s.shipping_postal_code,
            s.status,
            s.carrier,
            s.tracking_code,
            s.created_at_utc,
            s.dispatched_at_utc,
            s.delivered_at_utc
        FROM shipments.shipments s
        WHERE s.id = %s
    """
    _ITEMS_SQL = """
        SELECT
            si.id,
            si.product_id,
            si.sku,
            si.product_name,
            si.quantity
        FROM shipments.shipment_items si
        WHERE si.shipment_id = %s
        ORDER BY si.sku ASC
    """

    def __init__(self, db: DbQueryExecutor) -> None:
        self._db = db

    async def handle(self, shipment_id: UUID) -> Result[ShipmentResponse]:
        head = await self._db.fetch_one(self._HEAD_SQL, (shipment_id,))
        if head is None:
            return Result.failure(ShipmentErrors.not_found(shipment_id))
        item_rows = await self._db.fetch_all(self._ITEMS_SQL, (shipment_id,))
        items = [
            ShipmentItemResponse(
                id=r["id"],
                product_id=r["product_id"],
                sku=str(r["sku"]),
                product_name=str(r["product_name"]),
                quantity=int(r["quantity"]),
            )
            for r in item_rows
        ]
        return Result.success(_map_shipment_head(head, items))


@dataclass(frozen=True)
class ShipmentsApplication:
    get_shipments: Callable[[str | None], Awaitable[Result[list[ShipmentResponse]]]]
    get_shipment_by_id: Callable[[UUID], Awaitable[Result[ShipmentResponse]]]
    start_picking: Callable[[UUID], Awaitable[Result[None]]]
    mark_packed: Callable[[UUID], Awaitable[Result[None]]]
    dispatch_shipment: Callable[[DispatchShipmentCommand], Awaitable[Result[None]]]
    confirm_delivery: Callable[[UUID], Awaitable[Result[None]]]
