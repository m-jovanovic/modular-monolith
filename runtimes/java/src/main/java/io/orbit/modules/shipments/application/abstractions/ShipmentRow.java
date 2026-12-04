package io.orbit.modules.shipments.application.abstractions;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ShipmentRow(
        UUID id,
        String shipmentNumber,
        UUID orderId,
        String orderNumber,
        String recipientName,
        String shippingStreet,
        String shippingCity,
        String shippingCountry,
        String shippingPostalCode,
        String status,
        String carrier,
        String trackingCode,
        Instant createdAtUtc,
        Instant dispatchedAtUtc,
        Instant deliveredAtUtc,
        List<ShipmentItemRow> items) {
}
