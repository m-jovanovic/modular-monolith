from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from orbit.common.domain import Result
from orbit.modules.shipments.features.dispatch_shipment import (
    DispatchShipmentCommand,
)
from orbit.modules.shipments.features.get_shipment_by_id import (
    ShipmentResponse,
)


@dataclass(frozen=True)
class ShipmentsApplication:
    get_shipments: Callable[[str | None, UUID | None], Awaitable[Result[list[ShipmentResponse]]]]
    get_shipment_by_id: Callable[[UUID, UUID | None], Awaitable[Result[ShipmentResponse]]]
    start_picking: Callable[[UUID], Awaitable[Result[None]]]
    mark_packed: Callable[[UUID], Awaitable[Result[None]]]
    dispatch_shipment: Callable[[DispatchShipmentCommand], Awaitable[Result[None]]]
    confirm_delivery: Callable[[UUID], Awaitable[Result[None]]]
