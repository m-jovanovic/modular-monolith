package io.orbit.modules.orders.application.abstractions;

import java.math.BigDecimal;

public record OrdersOverviewRow(
        int totalOrders,
        int pendingStockCount,
        int confirmedCount,
        int shippedCount,
        int deliveredCount,
        int rejectedOrCancelledCount,
        BigDecimal confirmedRevenue) {
}
