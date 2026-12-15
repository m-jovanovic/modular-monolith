from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from modular_monolith.common.event_bus.events import IntegrationEvent


@dataclass(frozen=True)
class OrderCancellationAcceptedIntegrationEvent(IntegrationEvent):
    """Tells Orders and Inventory that Shipments accepted an order's cancellation: no shipment for the order was or
    will be picked, so the order is cancelled and its reserved stock can be released."""

    order_id: UUID
    order_number: str
