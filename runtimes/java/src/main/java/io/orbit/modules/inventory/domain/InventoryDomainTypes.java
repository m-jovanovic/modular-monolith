package io.orbit.modules.inventory.domain;

import io.orbit.common.domain.DomainError;
import io.orbit.common.domain.IDomainEvent;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

public final class InventoryDomainTypes {
    private InventoryDomainTypes() {
    }

    public enum StockMovementType {
        InitialStock,
        Restock,
        Adjustment,
        Reserved,
        Released,
        Dispatched
    }

    public enum ReservationStatus {
        Reserved,
        Committed,
        Released,
        Rejected
    }

    public record ReservedLineSnapshot(UUID productId, String sku, String productName, int quantity) {
    }

    public record LowStockDetectedDomainEvent(
            UUID id,
            Instant occurredOnUtc,
            UUID productId,
            String sku,
            String productName,
            int availableQuantity,
            int reorderThreshold) implements IDomainEvent {
        public LowStockDetectedDomainEvent(
                UUID productId,
                String sku,
                String productName,
                int availableQuantity,
                int reorderThreshold,
                Instant occurredOnUtc) {
            this(UUID.randomUUID(), occurredOnUtc, productId, sku, productName, availableQuantity, reorderThreshold);
        }
    }

    public record OrderStockReservedDomainEvent(
            UUID id,
            Instant occurredOnUtc,
            UUID orderId,
            String orderNumber,
            String recipientName,
            String shippingStreet,
            String shippingCity,
            String shippingCountry,
            String shippingPostalCode,
            List<ReservedLineSnapshot> reservedItems) implements IDomainEvent {
        public OrderStockReservedDomainEvent(
                UUID orderId,
                String orderNumber,
                String recipientName,
                String shippingStreet,
                String shippingCity,
                String shippingCountry,
                String shippingPostalCode,
                List<ReservedLineSnapshot> reservedItems,
                Instant occurredOnUtc) {
            this(UUID.randomUUID(), occurredOnUtc, orderId, orderNumber, recipientName,
                    shippingStreet, shippingCity, shippingCountry, shippingPostalCode, List.copyOf(reservedItems));
        }
    }

    public record OrderStockRejectedDomainEvent(
            UUID id,
            Instant occurredOnUtc,
            UUID orderId,
            String orderNumber,
            String reason) implements IDomainEvent {
        public OrderStockRejectedDomainEvent(UUID orderId, String orderNumber, String reason, Instant occurredOnUtc) {
            this(UUID.randomUUID(), occurredOnUtc, orderId, orderNumber, reason);
        }
    }

    public static final class InventoryErrors {
        public static final DomainError INVALID_QUANTITY =
                DomainError.problem("Inventory.InvalidQuantity", "Stock quantity must be positive.");
        public static final DomainError DISCONTINUED_RESTOCK_FORBIDDEN =
                DomainError.problem("Inventory.DiscontinuedProduct", "Cannot restock a discontinued product.");
        public static final DomainError NEGATIVE_ON_HAND =
                DomainError.problem("Inventory.NegativeOnHand", "Stock adjustment cannot reduce available stock below zero.");

        private InventoryErrors() {
        }

        public static DomainError stockItemNotFound(UUID productId) {
            return DomainError.notFound("Inventory.StockItemNotFound", "Stock item for product '" + productId + "' was not found.");
        }

        public static DomainError insufficientStock(String sku, int requested, int available) {
            return DomainError.conflict(
                    "Inventory.InsufficientStock",
                    "Insufficient available stock for SKU '" + sku + "': requested " + requested + ", available " + available + ".");
        }
    }

    public interface IStockRepository {
        Optional<StockItem> getByProductId(UUID productId);

        Map<UUID, StockItem> getByProductIdsForUpdate(Collection<UUID> productIds);

        Optional<StockReservation> getReservationByOrderId(UUID orderId);

        void insertStockItem(StockItem item);

        void updateStockItem(StockItem item);

        void insertMovement(StockMovement movement);

        void insertReservation(StockReservation reservation);

        void updateReservation(StockReservation reservation);
    }

    public interface IInventoryUnitOfWork {
        <T> T inTransaction(Supplier<T> action);
    }
}
