package io.orbit.modules.orders.domain;

import io.orbit.common.domain.Entity;
import io.orbit.common.domain.Result;
import io.orbit.modules.orders.domain.OrdersDomainTypes.OrderCancelledDomainEvent;
import io.orbit.modules.orders.domain.OrdersDomainTypes.OrderErrors;
import io.orbit.modules.orders.domain.OrdersDomainTypes.OrderLineSnapshot;
import io.orbit.modules.orders.domain.OrdersDomainTypes.OrderPlacedDomainEvent;
import io.orbit.modules.orders.domain.OrdersDomainTypes.OrderStatus;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public final class Order extends Entity {
    private static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

    public record OrderItem(
            UUID id,
            UUID orderId,
            UUID productId,
            String sku,
            String productName,
            int quantity,
            BigDecimal unitPrice,
            BigDecimal lineTotal) {
    }

    private UUID id;
    private String orderNumber;
    private UUID customerId;
    private String customerName;
    private String customerEmail;
    private String shippingStreet;
    private String shippingCity;
    private String shippingCountry;
    private String shippingPostalCode;
    private String currency;
    private BigDecimal totalAmount;
    private OrderStatus status;
    private String carrier;
    private String trackingCode;
    private String rejectionReason;
    private String cancellationReason;
    private Instant createdAtUtc;
    private Instant updatedAtUtc;
    private final List<OrderItem> items = new ArrayList<>();

    private Order() {
    }

    public static Result<Order> create(
            UUID customerId,
            String customerName,
            String recipientName,
            String customerEmail,
            String shippingStreet,
            String shippingCity,
            String shippingCountry,
            String shippingPostalCode,
            String currency,
            List<OrderLineSnapshot> lineSnapshots,
            Instant utcNow) {
        if (lineSnapshots == null || lineSnapshots.isEmpty()) {
            return Result.failure(OrderErrors.EMPTY_ORDER);
        }
        UUID orderId = UUID.randomUUID();
        String shortHex = orderId.toString().replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT);

        Order o = new Order();
        o.id = orderId;
        o.orderNumber = "ORB-" + DATE_FMT.format(utcNow) + "-" + shortHex;
        o.customerId = customerId;
        o.customerName = customerName.trim();
        o.customerEmail = customerEmail.trim().toLowerCase(Locale.ROOT);
        o.shippingStreet = shippingStreet.trim();
        o.shippingCity = shippingCity.trim();
        o.shippingCountry = shippingCountry.trim();
        o.shippingPostalCode = shippingPostalCode.trim();
        o.currency = currency.trim().toUpperCase(Locale.ROOT);
        o.status = OrderStatus.PendingStock;
        o.createdAtUtc = utcNow;
        o.updatedAtUtc = utcNow;

        BigDecimal sum = BigDecimal.ZERO;
        for (OrderLineSnapshot line : lineSnapshots) {
            BigDecimal lineTotal = line.unitPrice()
                    .multiply(BigDecimal.valueOf(line.quantity()))
                    .setScale(2, RoundingMode.HALF_EVEN);
            o.items.add(new OrderItem(
                    UUID.randomUUID(), orderId, line.productId(), line.sku(), line.productName(),
                    line.quantity(), line.unitPrice(), lineTotal));
            sum = sum.add(lineTotal);
        }
        o.totalAmount = sum.setScale(2, RoundingMode.HALF_EVEN);

        String effectiveRecipient = (recipientName != null && !recipientName.isBlank())
                ? recipientName.trim()
                : o.customerName;

        o.raise(new OrderPlacedDomainEvent(
                o.id, o.orderNumber, o.customerId, effectiveRecipient, o.customerEmail,
                o.shippingStreet, o.shippingCity, o.shippingCountry, o.shippingPostalCode,
                lineSnapshots, utcNow));
        return Result.success(o);
    }

    public static Order rehydrate(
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
            OrderStatus status,
            String carrier,
            String trackingCode,
            String rejectionReason,
            String cancellationReason,
            Instant createdAtUtc,
            Instant updatedAtUtc,
            List<OrderItem> existingItems) {
        Order o = new Order();
        o.id = id;
        o.orderNumber = orderNumber;
        o.customerId = customerId;
        o.customerName = customerName;
        o.customerEmail = customerEmail;
        o.shippingStreet = shippingStreet;
        o.shippingCity = shippingCity;
        o.shippingCountry = shippingCountry;
        o.shippingPostalCode = shippingPostalCode;
        o.currency = currency;
        o.totalAmount = totalAmount;
        o.status = status;
        o.carrier = carrier;
        o.trackingCode = trackingCode;
        o.rejectionReason = rejectionReason;
        o.cancellationReason = cancellationReason;
        o.createdAtUtc = createdAtUtc;
        o.updatedAtUtc = updatedAtUtc;
        o.items.addAll(existingItems);
        return o;
    }

    public void confirmStock(Instant utcNow) {
        if (status == OrderStatus.PendingStock) {
            status = OrderStatus.Confirmed;
            updatedAtUtc = utcNow;
        }
    }

    public void rejectNoStock(String reason, Instant utcNow) {
        if (status == OrderStatus.PendingStock) {
            status = OrderStatus.StockRejected;
            rejectionReason = reason;
            updatedAtUtc = utcNow;
        }
    }

    public Result<Void> cancel(String reason, Instant utcNow) {
        if (status != OrderStatus.PendingStock && status != OrderStatus.Confirmed) {
            return Result.failure(OrderErrors.cannotCancelInStatus(status));
        }
        String cleanReason = (reason == null || reason.isBlank()) ? "Customer requested cancellation" : reason.trim();
        status = OrderStatus.Cancelled;
        cancellationReason = cleanReason;
        updatedAtUtc = utcNow;
        raise(new OrderCancelledDomainEvent(id, orderNumber, cleanReason, utcNow));
        return Result.success();
    }

    public void markShipped(String newCarrier, String newTrackingCode, Instant utcNow) {
        if (status == OrderStatus.Cancelled || status == OrderStatus.StockRejected || status == OrderStatus.Delivered) {
            return;
        }
        status = OrderStatus.Shipped;
        carrier = newCarrier;
        trackingCode = newTrackingCode;
        updatedAtUtc = utcNow;
    }

    public void markDelivered(Instant utcNow) {
        if (status == OrderStatus.Shipped || status == OrderStatus.Confirmed) {
            status = OrderStatus.Delivered;
            updatedAtUtc = utcNow;
        }
    }

    public UUID id() {
        return id;
    }

    public String orderNumber() {
        return orderNumber;
    }

    public UUID customerId() {
        return customerId;
    }

    public String customerName() {
        return customerName;
    }

    public String customerEmail() {
        return customerEmail;
    }

    public String shippingStreet() {
        return shippingStreet;
    }

    public String shippingCity() {
        return shippingCity;
    }

    public String shippingCountry() {
        return shippingCountry;
    }

    public String shippingPostalCode() {
        return shippingPostalCode;
    }

    public String currency() {
        return currency;
    }

    public BigDecimal totalAmount() {
        return totalAmount;
    }

    public OrderStatus status() {
        return status;
    }

    public String carrier() {
        return carrier;
    }

    public String trackingCode() {
        return trackingCode;
    }

    public String rejectionReason() {
        return rejectionReason;
    }

    public String cancellationReason() {
        return cancellationReason;
    }

    public Instant createdAtUtc() {
        return createdAtUtc;
    }

    public Instant updatedAtUtc() {
        return updatedAtUtc;
    }

    public List<OrderItem> items() {
        return Collections.unmodifiableList(items);
    }
}
