from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from orbit.common.application import IntegrationEvent


@dataclass(frozen=True)
class OrderStockRejectedIntegrationEvent(IntegrationEvent):
    order_id: UUID
    order_number: str
    reason: str
