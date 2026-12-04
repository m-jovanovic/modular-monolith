package io.orbit.modules.orders.integrationevents;

import java.math.BigDecimal;
import java.util.UUID;

public record OrderLineItemContract(
        UUID productId,
        String sku,
        String productName,
        int quantity,
        BigDecimal unitPrice) {
}
