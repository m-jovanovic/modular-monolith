from __future__ import annotations

from dataclasses import dataclass


@dataclass(frozen=True)
class GetStockItemsQuery:
    low_stock_only: bool = False
