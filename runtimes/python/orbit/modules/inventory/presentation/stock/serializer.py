from __future__ import annotations

from typing import Any

from orbit.common.presentation import format_utc
from orbit.modules.inventory.application import StockItemResponse


def serialize_stock(s: StockItemResponse) -> dict[str, Any]:
    return {
        "id": str(s.id),
        "productId": str(s.product_id),
        "sku": s.sku,
        "productName": s.product_name,
        "quantityOnHand": s.quantity_on_hand,
        "quantityReserved": s.quantity_reserved,
        "availableQuantity": s.available_quantity,
        "reorderThreshold": s.reorder_threshold,
        "isLowStock": s.is_low_stock,
        "isDiscontinued": s.is_discontinued,
        "updatedAtUtc": format_utc(s.updated_at_utc),
    }
