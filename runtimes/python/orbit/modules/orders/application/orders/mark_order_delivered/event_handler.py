from __future__ import annotations

from orbit.common.application import OrbitException
from orbit.modules.orders.application.orders.mark_order_delivered.handler import MarkOrderDeliveredCommandHandler
from orbit.modules.shipments.integration_events import ShipmentDeliveredIntegrationEvent


class ShipmentDeliveredIntegrationEventHandler:
    def __init__(self, handler: MarkOrderDeliveredCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: ShipmentDeliveredIntegrationEvent) -> None:
        res = await self._handler.handle(ev.order_id)
        if res.is_failure:
            raise OrbitException("MarkOrderDeliveredCommand", res.error)
