from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from orbit.common.application import IntegrationEvent


@dataclass(frozen=True)
class ReservedOrderLineContract:
    product_id: UUID
    sku: str
    product_name: str
    quantity: int


@dataclass(frozen=True)
class OrderStockReservedIntegrationEvent(IntegrationEvent):
    order_id: UUID
    order_number: str
    recipient_name: str
    shipping_street: str
    shipping_city: str
    shipping_country: str
    shipping_postal_code: str
    reserved_items: tuple[ReservedOrderLineContract, ...]


@dataclass(frozen=True)
class OrderStockRejectedIntegrationEvent(IntegrationEvent):
    order_id: UUID
    order_number: str
    reason: str


@dataclass(frozen=True)
class LowStockDetectedIntegrationEvent(IntegrationEvent):
    product_id: UUID
    sku: str
    product_name: str
    available_quantity: int
    reorder_threshold: int
