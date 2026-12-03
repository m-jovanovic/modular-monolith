from __future__ import annotations

from dataclasses import dataclass
from decimal import Decimal
from uuid import UUID

from orbit.common.application import IntegrationEvent


@dataclass(frozen=True)
class ProductPublishedIntegrationEvent(IntegrationEvent):
    product_id: UUID
    sku: str
    name: str
    unit_price: Decimal
    currency: str
    initial_stock_quantity: int
    reorder_threshold: int


@dataclass(frozen=True)
class ProductPriceUpdatedIntegrationEvent(IntegrationEvent):
    product_id: UUID
    sku: str
    previous_unit_price: Decimal
    new_unit_price: Decimal
    currency: str


@dataclass(frozen=True)
class ProductDiscontinuedIntegrationEvent(IntegrationEvent):
    product_id: UUID
    sku: str
