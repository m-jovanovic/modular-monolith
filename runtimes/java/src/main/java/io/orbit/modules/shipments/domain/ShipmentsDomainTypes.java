package io.orbit.modules.shipments.domain;

import io.orbit.common.domain.DomainError;
import io.orbit.common.domain.IDomainEvent;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

public final class ShipmentsDomainTypes {
    private ShipmentsDomainTypes() {
    }

    public enum ShipmentStatus {
        Pending,
        Picking,
        Packed,
        Dispatched,
        Delivered,
        Cancelled
    }

    public record ShipmentItemInput(UUID productId, String sku, String productName, int quantity) {
    }

    public record ShipmentDispatchedDomainEvent(
            UUID id,
            Instant occurredOnUtc,
            UUID shipmentId,
            String shipmentNumber,
            UUID orderId,
            String carrier,
            String trackingCode) implements IDomainEvent {
        public ShipmentDispatchedDomainEvent(
                UUID shipmentId,
                String shipmentNumber,
                UUID orderId,
                String carrier,
                String trackingCode,
                Instant occurredOnUtc) {
            this(UUID.randomUUID(), occurredOnUtc, shipmentId, shipmentNumber, orderId, carrier, trackingCode);
        }
    }

    public record ShipmentDeliveredDomainEvent(
            UUID id,
            Instant occurredOnUtc,
            UUID shipmentId,
            String shipmentNumber,
            UUID orderId,
            Instant deliveredAtUtc) implements IDomainEvent {
        public ShipmentDeliveredDomainEvent(
                UUID shipmentId,
                String shipmentNumber,
                UUID orderId,
                Instant deliveredAtUtc) {
            this(UUID.randomUUID(), deliveredAtUtc, shipmentId, shipmentNumber, orderId, deliveredAtUtc);
        }
    }

    public static final class ShipmentErrors {
        private ShipmentErrors() {
        }

        public static DomainError notFound(UUID shipmentId) {
            return DomainError.notFound("Shipments.NotFound", "Shipment '" + shipmentId + "' was not found.");
        }

        public static DomainError invalidTransition(ShipmentStatus current, String action) {
            return DomainError.conflict(
                    "Shipments.InvalidTransition",
                    "Cannot perform '" + action + "' when shipment is in status '" + current + "'.");
        }
    }

    public interface IShipmentRepository {
        Optional<Shipment> getById(UUID id);

        Optional<Shipment> getByOrderId(UUID orderId);

        void insert(Shipment shipment);

        void update(Shipment shipment);
    }

    public interface IShipmentsUnitOfWork {
        <T> T inTransaction(Supplier<T> action);
    }
}
