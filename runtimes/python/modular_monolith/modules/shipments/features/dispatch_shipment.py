from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from fastapi import APIRouter, Depends, Response
from pydantic import BaseModel, ConfigDict

from modular_monolith.common.application import AuthContext, Clock, EventBus, Validator
from modular_monolith.common.domain import Result
from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.common.presentation import no_content_response, problem_response, require_permission
from modular_monolith.modules.shipments.contracts import ShipmentDispatchedIntegrationEvent
from modular_monolith.modules.shipments.database.shipment_repository import ShipmentRepository
from modular_monolith.modules.shipments.domain import ShipmentDispatchedDomainEvent, ShipmentErrors
from modular_monolith.modules.shipments.features.permissions import SHIPMENTS_MANAGE


@dataclass(frozen=True)
class DispatchShipmentCommand:
    shipment_id: UUID
    carrier: str
    tracking_code: str | None


class DispatchShipmentCommandHandler:
    def __init__(self, repo: ShipmentRepository, clock: Clock, db: ModuleDatabase) -> None:
        self._repo = repo
        self._clock = clock
        self._db = db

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
        await self._db.save_changes()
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


class DispatchShipmentRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    carrier: str = ""
    trackingCode: str | None = None


def register_dispatch_shipment_endpoint(
    router: APIRouter, handler: Callable[[DispatchShipmentCommand], Awaitable[Result[None]]]
) -> None:
    @router.post("/api/shipments/{shipment_id}/dispatch", status_code=204)
    async def dispatch_shipment(
        shipment_id: UUID,
        body: DispatchShipmentRequest,
        _auth: AuthContext = Depends(require_permission(SHIPMENTS_MANAGE)),
    ) -> Response:
        res = await handler(
            DispatchShipmentCommand(
                shipment_id=shipment_id,
                carrier=body.carrier,
                tracking_code=body.trackingCode,
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()
