package io.orbit.modules.orders.application.orders.getorderbyid;

import io.orbit.modules.orders.application.abstractions.OrderItemRow;
import java.math.BigDecimal;
import java.util.UUID;

public record OrderItemResponse(
        UUID id,
        UUID productId,
        String sku,
        String productName,
        int quantity,
        BigDecimal unitPrice,
        BigDecimal lineTotal) {

    public static OrderItemResponse fromRow(OrderItemRow row) {
        return new OrderItemResponse(
                row.id(), row.productId(), row.sku(), row.productName(),
                row.quantity(), row.unitPrice(), row.lineTotal());
    }
}
