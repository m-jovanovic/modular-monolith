from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from uuid import UUID

from modular_monolith.common.domain import new_uuid
from modular_monolith.modules.inventory.domain.stock.stock_movement_type import StockMovementType


@dataclass(frozen=True)
class StockMovement:
    id: UUID
    stock_item_id: UUID
    product_id: UUID
    sku: str
    movement_type: StockMovementType
    quantity_delta: int
    reference: str
    occurred_at_utc: datetime

    @staticmethod
    def create(
        stock_item_id: UUID,
        product_id: UUID,
        sku: str,
        movement_type: StockMovementType,
        quantity_delta: int,
        reference: str,
        occurred_at_utc: datetime,
    ) -> StockMovement:
        return StockMovement(
            id=new_uuid(),
            stock_item_id=stock_item_id,
            product_id=product_id,
            sku=sku,
            movement_type=movement_type,
            quantity_delta=quantity_delta,
            reference=reference,
            occurred_at_utc=occurred_at_utc,
        )
