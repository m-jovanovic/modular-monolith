from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from orbit.modules.shipments.domain import ShipmentItemInput


@dataclass(frozen=True)
class CreateShipmentForOrderCommand:
    order_id: UUID
    order_number: str
    recipient_name: str
    shipping_street: str
    shipping_city: str
    shipping_country: str
    shipping_postal_code: str
    items: tuple[ShipmentItemInput, ...]
    customer_id: UUID | None = None
