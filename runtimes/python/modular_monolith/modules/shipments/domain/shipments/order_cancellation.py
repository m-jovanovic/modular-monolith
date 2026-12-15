from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from uuid import UUID

from modular_monolith.common.domain import DomainEvent, Entity
from modular_monolith.modules.shipments.domain.shipments.shipment import Shipment


@dataclass(frozen=True)
class OrderCancellationAcceptedDomainEvent(DomainEvent):
    """Raised when Shipments accepts an order's cancellation because the warehouse has not started on it."""

    order_id: UUID
    order_number: str


class OrderCancellation(Entity):
    """Shipments' decision on an order's cancellation. Shipments is the single decision point: Orders hears about
    picking asynchronously, so only Shipments can tell whether the warehouse has started on the order."""

    def __init__(self, order_id: UUID) -> None:
        super().__init__()
        self.order_id = order_id

    @staticmethod
    def decide(
        order_id: UUID, order_number: str, shipment: Shipment | None, utc_now: datetime
    ) -> OrderCancellation | None:
        """Accepts the cancellation when the order has no shipment yet or its shipment is still Pending (which is
        then cancelled), and refuses it (None) once the warehouse has started picking."""
        if shipment is not None and shipment.cancel_before_fulfilment(utc_now).is_failure:
            return None
        cancellation = OrderCancellation(order_id)
        cancellation._raise(
            OrderCancellationAcceptedDomainEvent(occurred_on_utc=utc_now, order_id=order_id, order_number=order_number)
        )
        return cancellation
