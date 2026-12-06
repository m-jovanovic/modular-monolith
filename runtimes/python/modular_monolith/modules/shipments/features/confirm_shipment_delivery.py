from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from fastapi import APIRouter, Depends, Response

from modular_monolith.common.application import AuthContext, Clock, EventBus, Validator
from modular_monolith.common.domain import Result
from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.common.presentation import no_content_response, problem_response, require_permission
from modular_monolith.modules.shipments.contracts import ShipmentDeliveredIntegrationEvent
from modular_monolith.modules.shipments.database.shipment_repository import ShipmentRepository
from modular_monolith.modules.shipments.domain import ShipmentDeliveredDomainEvent, ShipmentErrors
from modular_monolith.modules.shipments.features.permissions import SHIPMENTS_MANAGE


@dataclass(frozen=True)
class ConfirmShipmentDeliveryCommand:
    shipment_id: UUID


class ConfirmShipmentDeliveryCommandHandler:
    def __init__(self, repo: ShipmentRepository, clock: Clock, db: ModuleDatabase) -> None:
        self._repo = repo
        self._clock = clock
        self._db = db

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
        await self._db.save_changes()
        return Result.success()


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


def register_confirm_shipment_delivery_endpoint(
    router: APIRouter, handler: Callable[[UUID], Awaitable[Result[None]]]
) -> None:
    @router.post("/api/shipments/{shipment_id}/deliver", status_code=204)
    async def confirm_delivery(
        shipment_id: UUID,
        _auth: AuthContext = Depends(require_permission(SHIPMENTS_MANAGE)),
    ) -> Response:
        res = await handler(shipment_id)
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()
