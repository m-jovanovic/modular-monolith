from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from uuid import UUID


@dataclass(frozen=True)
class StockItemResponse:
    id: UUID
    product_id: UUID
    sku: str
    product_name: str
    quantity_on_hand: int
    quantity_reserved: int
    available_quantity: int
    reorder_threshold: int
    is_low_stock: bool
    is_discontinued: bool
    updated_at_utc: datetime


def map_stock_row(r: dict[str, object]) -> StockItemResponse:
    return StockItemResponse(
        id=r["id"],  # type: ignore[arg-type]
        product_id=r["product_id"],  # type: ignore[arg-type]
        sku=str(r["sku"]),
        product_name=str(r["product_name"]),
        quantity_on_hand=int(r["quantity_on_hand"]),  # type: ignore[arg-type]
        quantity_reserved=int(r["quantity_reserved"]),  # type: ignore[arg-type]
        available_quantity=int(r["available_quantity"]),  # type: ignore[arg-type]
        reorder_threshold=int(r["reorder_threshold"]),  # type: ignore[arg-type]
        is_low_stock=bool(r["is_low_stock"]),
        is_discontinued=bool(r["is_discontinued"]),
        updated_at_utc=r["updated_at_utc"],  # type: ignore[arg-type]
    )
