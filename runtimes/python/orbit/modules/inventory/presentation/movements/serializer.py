from __future__ import annotations

from typing import Any

from orbit.common.presentation import format_utc
from orbit.modules.inventory.application import StockMovementResponse


def serialize_movement(m: StockMovementResponse) -> dict[str, Any]:
    return {
        "id": str(m.id),
        "productId": str(m.product_id),
        "sku": m.sku,
        "movementType": m.movement_type,
        "quantityDelta": m.quantity_delta,
        "reference": m.reference,
        "occurredAtUtc": format_utc(m.occurred_at_utc),
    }
