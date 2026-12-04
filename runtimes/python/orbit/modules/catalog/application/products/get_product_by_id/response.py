from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from decimal import Decimal
from uuid import UUID


@dataclass(frozen=True)
class ProductResponse:
    id: UUID
    category_id: UUID
    category_name: str
    sku: str
    name: str
    description: str
    unit_price: Decimal
    currency: str
    weight_grams: int
    initial_stock_quantity: int
    reorder_threshold: int
    status: str
    created_at_utc: datetime
    updated_at_utc: datetime


def map_product_row(r: dict[str, object]) -> ProductResponse:
    return ProductResponse(
        id=r["id"],  # type: ignore[arg-type]
        category_id=r["category_id"],  # type: ignore[arg-type]
        category_name=str(r["category_name"]),
        sku=str(r["sku"]),
        name=str(r["name"]),
        description=str(r["description"]),
        unit_price=Decimal(str(r["unit_price"])),
        currency=str(r["currency"]),
        weight_grams=int(r["weight_grams"]),  # type: ignore[arg-type]
        initial_stock_quantity=int(r["initial_stock_quantity"]),  # type: ignore[arg-type]
        reorder_threshold=int(r["reorder_threshold"]),  # type: ignore[arg-type]
        status=str(r["status"]),
        created_at_utc=r["created_at_utc"],  # type: ignore[arg-type]
        updated_at_utc=r["updated_at_utc"],  # type: ignore[arg-type]
    )
