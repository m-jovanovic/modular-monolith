package io.orbit.modules.orders.application.abstractions;

import java.math.BigDecimal;
import java.util.UUID;

public record OrderItemRow(
        UUID id,
        UUID productId,
        String sku,
        String productName,
        int quantity,
        BigDecimal unitPrice,
        BigDecimal lineTotal) {
}
