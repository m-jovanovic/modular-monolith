from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from orbit.common.application import IntegrationEvent


@dataclass(frozen=True)
class ProductDiscontinuedIntegrationEvent(IntegrationEvent):
    product_id: UUID
    sku: str
