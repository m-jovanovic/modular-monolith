package io.orbit.modules.orders.domain;

import io.orbit.common.domain.DomainError;
import io.orbit.common.domain.IDomainEvent;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

public final class OrdersDomainTypes {
    private OrdersDomainTypes() {
    }

    public enum OrderStatus {
        PendingStock,
        Confirmed,
        Shipped,
        Delivered,
        StockRejected,
        Cancelled
    }

    public record OrderLineSnapshot(
            UUID productId,
            String sku,
            String productName,
            int quantity,
            BigDecimal unitPrice) {
    }

    public record OrderPlacedDomainEvent(
            UUID id,
            Instant occurredOnUtc,
            UUID orderId,
            String orderNumber,
            UUID customerId,
            String customerName,
            String customerEmail,
            String shippingStreet,
            String shippingCity,
            String shippingCountry,
            String shippingPostalCode,
            List<OrderLineSnapshot> items) implements IDomainEvent {
        public OrderPlacedDomainEvent(
                UUID orderId,
                String orderNumber,
                UUID customerId,
                String customerName,
                String customerEmail,
                String shippingStreet,
                String shippingCity,
                String shippingCountry,
                String shippingPostalCode,
                List<OrderLineSnapshot> items,
                Instant occurredOnUtc) {
            this(UUID.randomUUID(), occurredOnUtc, orderId, orderNumber, customerId,
                    customerName, customerEmail, shippingStreet, shippingCity, shippingCountry, shippingPostalCode,
                    List.copyOf(items));
        }
    }

    public record OrderCancelledDomainEvent(
            UUID id,
            Instant occurredOnUtc,
            UUID orderId,
            String orderNumber,
            String reason) implements IDomainEvent {
        public OrderCancelledDomainEvent(UUID orderId, String orderNumber, String reason, Instant occurredOnUtc) {
            this(UUID.randomUUID(), occurredOnUtc, orderId, orderNumber, reason);
        }
    }

    public static final class OrderErrors {
        public static final DomainError EMPTY_ORDER =
                DomainError.problem("Orders.EmptyItems", "An order must contain at least one line item.");
        public static final DomainError MIXED_CURRENCIES =
                DomainError.problem("Orders.MixedCurrencies", "All items in an order must share the same currency.");

        private OrderErrors() {
        }

        public static DomainError notFound(UUID orderId) {
            return DomainError.notFound("Orders.NotFound", "Order '" + orderId + "' was not found.");
        }

        public static DomainError customerNotFound(UUID customerId) {
            return DomainError.notFound("Orders.CustomerNotFound", "Customer '" + customerId + "' has not been registered in Orders.");
        }

        public static DomainError productUnavailable(UUID productId) {
            return DomainError.problem("Orders.ProductUnavailable", "Product '" + productId + "' is not active in the catalog.");
        }

        public static DomainError cannotCancelInStatus(OrderStatus status) {
            return DomainError.conflict("Orders.CannotCancel", "Order in status '" + status + "' cannot be cancelled.");
        }
    }

    public interface ICustomerRepository {
        Optional<Customer> getCustomerById(UUID id);

        void insert(Customer customer);

        void update(Customer customer);
    }

    public interface IOrderRepository {
        Optional<Order> getOrderById(UUID id);

        void insert(Order order);

        void update(Order order);
    }

    public interface IOrdersUnitOfWork {
        <T> T inTransaction(Supplier<T> action);
    }
}
