package io.modularmonolith.modules.orders.database;

import java.util.List;

public record OrdersOverviewResponse(
        int totalOrders,
        int pendingStockCount,
        int confirmedCount,
        int shippedCount,
        int deliveredCount,
        int rejectedOrCancelledCount,
        List<CurrencyAmountResponse> confirmedRevenueByCurrency) {
}
