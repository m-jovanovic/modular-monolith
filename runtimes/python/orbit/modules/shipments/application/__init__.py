from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from orbit.common.domain import Result
from orbit.modules.shipments.application.abstractions import ShipmentsUnitOfWork
from orbit.modules.shipments.application.shipments import (
    CancelShipmentByOrderCommand,
    CancelShipmentByOrderCommandHandler,
    ConfirmShipmentDeliveryCommand,
    ConfirmShipmentDeliveryCommandHandler,
    CreateShipmentForOrderCommand,
    CreateShipmentForOrderCommandHandler,
    DispatchShipmentCommand,
    DispatchShipmentCommandHandler,
    GetShipmentByIdQuery,
    GetShipmentByIdQueryHandler,
    GetShipmentsQuery,
    GetShipmentsQueryHandler,
    MarkShipmentPackedCommand,
    MarkShipmentPackedCommandHandler,
    OrderCancelledIntegrationEventHandler,
    OrderStockReservedIntegrationEventHandler,
    ShipmentDeliveredDomainEventHandler,
    ShipmentDispatchedDomainEventHandler,
    ShipmentItemResponse,
    ShipmentResponse,
    StartShipmentPickingCommand,
    StartShipmentPickingCommandHandler,
)


@dataclass(frozen=True)
class ShipmentsApplication:
    get_shipments: Callable[[str | None, UUID | None], Awaitable[Result[list[ShipmentResponse]]]]
    get_shipment_by_id: Callable[[UUID, UUID | None], Awaitable[Result[ShipmentResponse]]]
    start_picking: Callable[[UUID], Awaitable[Result[None]]]
    mark_packed: Callable[[UUID], Awaitable[Result[None]]]
    dispatch_shipment: Callable[[DispatchShipmentCommand], Awaitable[Result[None]]]
    confirm_delivery: Callable[[UUID], Awaitable[Result[None]]]


__all__ = [
    "CancelShipmentByOrderCommand",
    "CancelShipmentByOrderCommandHandler",
    "ConfirmShipmentDeliveryCommand",
    "ConfirmShipmentDeliveryCommandHandler",
    "CreateShipmentForOrderCommand",
    "CreateShipmentForOrderCommandHandler",
    "DispatchShipmentCommand",
    "DispatchShipmentCommandHandler",
    "GetShipmentByIdQuery",
    "GetShipmentByIdQueryHandler",
    "GetShipmentsQuery",
    "GetShipmentsQueryHandler",
    "MarkShipmentPackedCommand",
    "MarkShipmentPackedCommandHandler",
    "OrderCancelledIntegrationEventHandler",
    "OrderStockReservedIntegrationEventHandler",
    "ShipmentDeliveredDomainEventHandler",
    "ShipmentDispatchedDomainEventHandler",
    "ShipmentItemResponse",
    "ShipmentResponse",
    "ShipmentsApplication",
    "ShipmentsUnitOfWork",
    "StartShipmentPickingCommand",
    "StartShipmentPickingCommandHandler",
]
