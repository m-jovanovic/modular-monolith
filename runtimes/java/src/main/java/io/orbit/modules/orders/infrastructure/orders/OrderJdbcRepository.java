package io.orbit.modules.orders.infrastructure.orders;

import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.modules.orders.domain.orders.IOrderRepository;
import io.orbit.modules.orders.domain.orders.Order;
import io.orbit.modules.orders.domain.orders.OrderStatus;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class OrderJdbcRepository implements IOrderRepository {
    private record HeadRow(
            UUID id,
            String orderNumber,
            UUID customerId,
            String customerName,
            String customerEmail,
            String street,
            String city,
            String country,
            String postal,
            String currency,
            BigDecimal totalAmount,
            String status,
            String carrier,
            String trackingCode,
            String rejectionReason,
            String cancellationReason,
            Instant createdAtUtc,
            Instant updatedAtUtc) {
    }

    private final JdbcTemplate jdbc;
    private final ModuleOutboxSupport outbox;

    public OrderJdbcRepository(JdbcTemplate jdbc, ModuleOutboxSupport outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    @Override
    public Optional<Order> getOrderById(UUID id) {
        List<HeadRow> heads = jdbc.query(
                "SELECT id, order_number, customer_id, customer_name, customer_email, shipping_street, shipping_city, shipping_country, shipping_postal_code, currency, total_amount, status, carrier, tracking_code, rejection_reason, cancellation_reason, created_at_utc, updated_at_utc "
                        + "FROM orders.orders WHERE id = ?",
                (rs, n) -> new HeadRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("order_number"),
                        rs.getObject("customer_id", UUID.class),
                        rs.getString("customer_name"),
                        rs.getString("customer_email"),
                        rs.getString("shipping_street"),
                        rs.getString("shipping_city"),
                        rs.getString("shipping_country"),
                        rs.getString("shipping_postal_code"),
                        rs.getString("currency"),
                        rs.getBigDecimal("total_amount"),
                        rs.getString("status"),
                        rs.getString("carrier"),
                        rs.getString("tracking_code"),
                        rs.getString("rejection_reason"),
                        rs.getString("cancellation_reason"),
                        rs.getTimestamp("created_at_utc").toInstant(),
                        rs.getTimestamp("updated_at_utc").toInstant()),
                id);
        if (heads.isEmpty()) {
            return Optional.empty();
        }
        HeadRow h = heads.get(0);
        List<Order.OrderItem> items = jdbc.query(
                "SELECT id, order_id, product_id, sku, product_name, quantity, unit_price, line_total "
                        + "FROM orders.order_items WHERE order_id = ? ORDER BY sku ASC",
                (rs, n) -> new Order.OrderItem(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("product_id", UUID.class),
                        rs.getString("sku"),
                        rs.getString("product_name"),
                        rs.getInt("quantity"),
                        rs.getBigDecimal("unit_price"),
                        rs.getBigDecimal("line_total")),
                id);
        return Optional.of(Order.rehydrate(
                h.id(), h.orderNumber(), h.customerId(), h.customerName(), h.customerEmail(),
                h.street(), h.city(), h.country(), h.postal(), h.currency(), h.totalAmount(),
                OrderStatus.valueOf(h.status()), h.carrier(), h.trackingCode(),
                h.rejectionReason(), h.cancellationReason(), h.createdAtUtc(), h.updatedAtUtc(), items));
    }

    @Override
    public void insert(Order o) {
        jdbc.update(
                "INSERT INTO orders.orders (id, order_number, customer_id, customer_name, customer_email, shipping_street, shipping_city, shipping_country, shipping_postal_code, currency, total_amount, status, carrier, tracking_code, rejection_reason, cancellation_reason, created_at_utc, updated_at_utc) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                o.id(), o.orderNumber(), o.customerId(), o.customerName(), o.customerEmail(),
                o.shippingStreet(), o.shippingCity(), o.shippingCountry(), o.shippingPostalCode(),
                o.currency(), o.totalAmount(), o.status().name(), o.carrier(), o.trackingCode(),
                o.rejectionReason(), o.cancellationReason(),
                Timestamp.from(o.createdAtUtc()), Timestamp.from(o.updatedAtUtc()));
        for (Order.OrderItem i : o.items()) {
            jdbc.update(
                    "INSERT INTO orders.order_items (id, order_id, product_id, sku, product_name, quantity, unit_price, line_total) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    i.id(), i.orderId(), i.productId(), i.sku(), i.productName(),
                    i.quantity(), i.unitPrice(), i.lineTotal());
        }
        outbox.persistDomainEvents(List.of(o));
    }

    @Override
    public void update(Order o) {
        jdbc.update(
                "UPDATE orders.orders SET status = ?, carrier = ?, tracking_code = ?, rejection_reason = ?, cancellation_reason = ?, updated_at_utc = ? WHERE id = ?",
                o.status().name(), o.carrier(), o.trackingCode(), o.rejectionReason(), o.cancellationReason(),
                Timestamp.from(o.updatedAtUtc()), o.id());
        outbox.persistDomainEvents(List.of(o));
    }
}
