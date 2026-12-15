from __future__ import annotations

from enum import StrEnum


class OrderStatus(StrEnum):
    PENDING_STOCK = "PendingStock"
    CONFIRMED = "Confirmed"
    SHIPPED = "Shipped"
    DELIVERED = "Delivered"
    STOCK_REJECTED = "StockRejected"
    CANCELLATION_PENDING = "CancellationPending"
    CANCELLED = "Cancelled"
