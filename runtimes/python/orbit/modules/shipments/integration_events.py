from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from uuid import UUID

from orbit.common.application import IntegrationEvent


@dataclass(frozen=True)
class ShipmentDispatchedIntegrationEvent(IntegrationEvent):
    shipment_id: UUID
    shipment_number: str
    order_id: UUID
    carrier: str
    tracking_code: str


@dataclass(frozen=True)
class ShipmentDeliveredIntegrationEvent(IntegrationEvent):
    shipment_id: UUID
    shipment_number: str
    order_id: UUID
    delivered_at_utc: datetime
