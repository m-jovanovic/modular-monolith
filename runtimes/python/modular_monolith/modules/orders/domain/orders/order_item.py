from __future__ import annotations

from dataclasses import dataclass
from decimal import Decimal
from uuid import UUID

from modular_monolith.common.domain import new_uuid, round_money


@dataclass(frozen=True)
class OrderItem:
    id: UUID
    order_id: UUID
    product_id: UUID
    sku: str
    product_name: str
    quantity: int
    unit_price: Decimal
    line_total: Decimal

    @staticmethod
    def create(
        order_id: UUID,
        product_id: UUID,
        sku: str,
        product_name: str,
        quantity: int,
        unit_price: Decimal,
    ) -> OrderItem:
        return OrderItem(
            id=new_uuid(),
            order_id=order_id,
            product_id=product_id,
            sku=sku,
            product_name=product_name,
            quantity=quantity,
            unit_price=unit_price,
            line_total=round_money(unit_price * quantity),
        )
