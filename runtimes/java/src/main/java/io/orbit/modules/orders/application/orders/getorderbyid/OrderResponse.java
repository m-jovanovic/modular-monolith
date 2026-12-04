package io.orbit.modules.orders.application.orders.getorderbyid;

import io.orbit.modules.orders.application.abstractions.OrderRow;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record OrderResponse(
        UUID id,
        String orderNumber,
        UUID customerId,
        String customerName,
        String customerEmail,
        String shippingStreet,
        String shippingCity,
        String shippingCountry,
        String shippingPostalCode,
        String currency,
        BigDecimal totalAmount,
        String status,
        String carrier,
        String trackingCode,
        String rejectionReason,
        String cancellationReason,
        Instant createdAtUtc,
        Instant updatedAtUtc,
        List<OrderItemResponse> items) {

    public static OrderResponse fromRow(OrderRow row) {
        return new OrderResponse(
                row.id(),
                row.orderNumber(),
                row.customerId(),
                row.customerName(),
                row.customerEmail(),
                row.shippingStreet(),
                row.shippingCity(),
                row.shippingCountry(),
                row.shippingPostalCode(),
                row.currency(),
                row.totalAmount(),
                row.status(),
                row.carrier(),
                row.trackingCode(),
                row.rejectionReason(),
                row.cancellationReason(),
                row.createdAtUtc(),
                row.updatedAtUtc(),
                row.items().stream().map(OrderItemResponse::fromRow).toList());
    }
}
