from __future__ import annotations

from dataclasses import dataclass
from decimal import Decimal


@dataclass(frozen=True)
class OrdersOverviewResponse:
    total_orders: int
    pending_stock_count: int
    confirmed_count: int
    shipped_count: int
    delivered_count: int
    rejected_or_cancelled_count: int
    confirmed_revenue: Decimal
