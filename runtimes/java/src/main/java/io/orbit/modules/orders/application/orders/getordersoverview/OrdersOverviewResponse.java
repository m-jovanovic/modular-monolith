package io.orbit.modules.orders.application.orders.getordersoverview;

import io.orbit.modules.orders.application.abstractions.OrdersOverviewRow;
import java.math.BigDecimal;

public record OrdersOverviewResponse(
        int totalOrders,
        int pendingStockCount,
        int confirmedCount,
        int shippedCount,
        int deliveredCount,
        int rejectedOrCancelledCount,
        BigDecimal confirmedRevenue) {

    public static OrdersOverviewResponse fromRow(OrdersOverviewRow row) {
        return new OrdersOverviewResponse(
                row.totalOrders(),
                row.pendingStockCount(),
                row.confirmedCount(),
                row.shippedCount(),
                row.deliveredCount(),
                row.rejectedOrCancelledCount(),
                row.confirmedRevenue());
    }
}
