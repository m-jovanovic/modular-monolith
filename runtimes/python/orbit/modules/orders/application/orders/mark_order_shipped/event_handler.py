from __future__ import annotations

from orbit.common.application import OrbitException
from orbit.modules.orders.application.orders.mark_order_shipped.handler import MarkOrderShippedCommandHandler
from orbit.modules.shipments.integration_events import ShipmentDispatchedIntegrationEvent


class ShipmentDispatchedIntegrationEventHandler:
    def __init__(self, handler: MarkOrderShippedCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: ShipmentDispatchedIntegrationEvent) -> None:
        res = await self._handler.handle(ev.order_id, ev.carrier, ev.tracking_code)
        if res.is_failure:
            raise OrbitException("MarkOrderShippedCommand", res.error)
