from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from fastapi import APIRouter, Depends, Response

from modular_monolith.common.application import AuthContext, Clock, Validator
from modular_monolith.common.domain import Result
from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.common.presentation import no_content_response, problem_response, require_permission
from modular_monolith.modules.shipments.database.shipment_repository import ShipmentRepository
from modular_monolith.modules.shipments.domain import ShipmentErrors
from modular_monolith.modules.shipments.features.permissions import SHIPMENTS_MANAGE


@dataclass(frozen=True)
class StartShipmentPickingCommand:
    shipment_id: UUID


class StartShipmentPickingCommandHandler:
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

        res = shipment.start_picking(self._clock.now_utc())
        if res.is_failure:
            return res

        self._repo.update(shipment)
        await self._db.save_changes()
        return Result.success()


def register_start_shipment_picking_endpoint(
    router: APIRouter, handler: Callable[[UUID], Awaitable[Result[None]]]
) -> None:
    @router.post("/api/shipments/{shipment_id}/start-picking", status_code=204)
    async def start_picking(
        shipment_id: UUID,
        _auth: AuthContext = Depends(require_permission(SHIPMENTS_MANAGE)),
    ) -> Response:
        res = await handler(shipment_id)
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()
