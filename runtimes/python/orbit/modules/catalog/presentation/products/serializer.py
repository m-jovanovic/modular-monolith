from __future__ import annotations

from typing import Any

from orbit.common.presentation import format_utc, to_money
from orbit.modules.catalog.application import ProductResponse


def serialize_product(p: ProductResponse) -> dict[str, Any]:
    return {
        "id": str(p.id),
        "categoryId": str(p.category_id),
        "categoryName": p.category_name,
        "sku": p.sku,
        "name": p.name,
        "description": p.description,
        "unitPrice": to_money(p.unit_price),
        "currency": p.currency,
        "weightGrams": p.weight_grams,
        "initialStockQuantity": p.initial_stock_quantity,
        "reorderThreshold": p.reorder_threshold,
        "status": p.status,
        "createdAtUtc": format_utc(p.created_at_utc),
        "updatedAtUtc": format_utc(p.updated_at_utc),
    }
