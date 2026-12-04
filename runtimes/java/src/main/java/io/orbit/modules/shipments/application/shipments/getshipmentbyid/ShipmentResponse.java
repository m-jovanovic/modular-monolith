package io.orbit.modules.shipments.application.shipments.getshipmentbyid;

import io.orbit.modules.shipments.application.abstractions.ShipmentRow;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ShipmentResponse(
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
        List<ShipmentItemResponse> items) {

    public static ShipmentResponse fromRow(ShipmentRow row) {
        return new ShipmentResponse(
                row.id(),
                row.shipmentNumber(),
                row.orderId(),
                row.orderNumber(),
                row.recipientName(),
                row.shippingStreet(),
                row.shippingCity(),
                row.shippingCountry(),
                row.shippingPostalCode(),
                row.status(),
                row.carrier(),
                row.trackingCode(),
                row.createdAtUtc(),
                row.dispatchedAtUtc(),
                row.deliveredAtUtc(),
                row.items().stream().map(ShipmentItemResponse::fromRow).toList());
    }
}
