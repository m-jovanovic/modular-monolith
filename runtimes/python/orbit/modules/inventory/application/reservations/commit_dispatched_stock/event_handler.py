from __future__ import annotations

from orbit.common.application import OrbitException
from orbit.modules.inventory.application.reservations.commit_dispatched_stock.command import (
    CommitDispatchedStockCommand,
)
from orbit.modules.inventory.application.reservations.commit_dispatched_stock.handler import (
    CommitDispatchedStockCommandHandler,
)
from orbit.modules.shipments.integration_events import ShipmentDispatchedIntegrationEvent


class ShipmentDispatchedIntegrationEventHandler:
    def __init__(self, handler: CommitDispatchedStockCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: ShipmentDispatchedIntegrationEvent) -> None:
        res = await self._handler.handle(
            CommitDispatchedStockCommand(order_id=ev.order_id, shipment_number=ev.shipment_number)
        )
        if res.is_failure:
            raise OrbitException("CommitDispatchedStockCommand", res.error)
