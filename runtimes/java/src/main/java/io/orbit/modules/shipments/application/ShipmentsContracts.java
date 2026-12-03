package io.orbit.modules.shipments.application;

import io.orbit.common.application.ICommand;
import io.orbit.common.application.IQuery;
import io.orbit.modules.shipments.domain.ShipmentsDomainTypes.ShipmentItemInput;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class ShipmentsContracts {
    private ShipmentsContracts() {
    }

    public record ShipmentItemResponse(
            UUID id,
            UUID productId,
            String sku,
            String productName,
            int quantity) {
    }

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
    }

    public record CreateShipmentForOrderCommand(
            UUID orderId,
            String orderNumber,
            String recipientName,
            String shippingStreet,
            String shippingCity,
            String shippingCountry,
            String shippingPostalCode,
            List<ShipmentItemInput> items) implements ICommand<UUID> {
    }

    public record DispatchShipmentCommand(
            UUID shipmentId,
            String carrier,
            String trackingCode) implements ICommand<Void> {
    }

    public record GetShipmentsQuery(String status) implements IQuery<List<ShipmentResponse>> {
    }

    public record GetShipmentByIdQuery(UUID shipmentId) implements IQuery<ShipmentResponse> {
    }

    public interface IShipmentsReadQueries {
        List<ShipmentResponse> findShipments(String status);

        Optional<ShipmentResponse> findShipmentById(UUID shipmentId);
    }
}
