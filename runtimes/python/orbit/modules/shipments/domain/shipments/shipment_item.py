from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID, uuid4


@dataclass(frozen=True)
class ShipmentItem:
    id: UUID
    shipment_id: UUID
    product_id: UUID
    sku: str
    product_name: str
    quantity: int

    @staticmethod
    def create(
        shipment_id: UUID,
        product_id: UUID,
        sku: str,
        product_name: str,
        quantity: int,
    ) -> ShipmentItem:
        return ShipmentItem(
            id=uuid4(),
            shipment_id=shipment_id,
            product_id=product_id,
            sku=sku,
            product_name=product_name,
            quantity=quantity,
        )
