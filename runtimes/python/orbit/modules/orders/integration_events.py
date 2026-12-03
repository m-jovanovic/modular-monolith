from __future__ import annotations

from dataclasses import dataclass
from decimal import Decimal
from uuid import UUID

from orbit.common.application import IntegrationEvent


@dataclass(frozen=True)
class OrderLineItemContract:
    product_id: UUID
    sku: str
    product_name: str
    quantity: int
    unit_price: Decimal


@dataclass(frozen=True)
class OrderPlacedIntegrationEvent(IntegrationEvent):
    order_id: UUID
    order_number: str
    customer_id: UUID
    customer_name: str
    customer_email: str
    shipping_street: str
    shipping_city: str
    shipping_country: str
    shipping_postal_code: str
    items: tuple[OrderLineItemContract, ...]


@dataclass(frozen=True)
class OrderCancelledIntegrationEvent(IntegrationEvent):
    order_id: UUID
    order_number: str
    reason: str
