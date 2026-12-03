package io.orbit.modules.orders.infrastructure;

import io.orbit.common.application.PagedList;
import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.modules.orders.application.OrdersContracts.IOrdersReadQueries;
import io.orbit.modules.orders.application.OrdersContracts.OrderItemResponse;
import io.orbit.modules.orders.application.OrdersContracts.OrderResponse;
import io.orbit.modules.orders.application.OrdersContracts.OrdersOverviewResponse;
import io.orbit.modules.orders.domain.Customer;
import io.orbit.modules.orders.domain.Order;
import io.orbit.modules.orders.domain.OrdersDomainTypes.ICustomerRepository;
import io.orbit.modules.orders.domain.OrdersDomainTypes.IOrderRepository;
import io.orbit.modules.orders.domain.OrdersDomainTypes.OrderStatus;
import java.math.BigDecimal;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

final class OrdersJdbcStore implements ICustomerRepository, IOrderRepository, IOrdersReadQueries {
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

    OrdersJdbcStore(JdbcTemplate jdbc, ModuleOutboxSupport outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    @Override
    public Optional<Customer> getCustomerById(UUID id) {
        List<Customer> rows = jdbc.query(
                "SELECT id, email, first_name, last_name, created_at_utc FROM orders.customers WHERE id = ?",
                (rs, n) -> Customer.rehydrate(
                        rs.getObject("id", UUID.class),
                        rs.getString("email"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getTimestamp("created_at_utc").toInstant()),
                id);
        return rows.stream().findFirst();
    }

    @Override
    public void insert(Customer c) {
        jdbc.update(
                "INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc) VALUES (?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING",
                c.id(), c.email(), c.firstName(), c.lastName(), Timestamp.from(c.createdAtUtc()));
        outbox.persistDomainEvents(List.of(c));
    }

    @Override
    public void update(Customer c) {
        jdbc.update(
                "UPDATE orders.customers SET first_name = ?, last_name = ? WHERE id = ?",
                c.firstName(), c.lastName(), c.id());
        outbox.persistDomainEvents(List.of(c));
    }

    @Override
    public Optional<Order> getOrderById(UUID id) {
        List<HeadRow> heads = jdbc.query(
                "SELECT id, order_number, customer_id, customer_name, customer_email, shipping_street, shipping_city, shipping_country, shipping_postal_code, currency, total_amount, status, carrier, tracking_code, rejection_reason, cancellation_reason, created_at_utc, updated_at_utc "
                        + "FROM orders.orders WHERE id = ?",
                (rs, n) -> mapHead(rs),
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

    @Override
    public Optional<OrderResponse> findOrderById(UUID orderId) {
        List<HeadRow> heads = jdbc.query(
                "SELECT id, order_number, customer_id, customer_name, customer_email, shipping_street, shipping_city, shipping_country, shipping_postal_code, currency, total_amount, status, carrier, tracking_code, rejection_reason, cancellation_reason, created_at_utc, updated_at_utc "
                        + "FROM orders.orders WHERE id = ?",
                (rs, n) -> mapHead(rs),
                orderId);
        if (heads.isEmpty()) {
            return Optional.empty();
        }
        List<OrderItemResponse> items = jdbc.query(
                "SELECT id, product_id, sku, product_name, quantity, unit_price, line_total "
                        + "FROM orders.order_items WHERE order_id = ? ORDER BY sku ASC",
                (rs, n) -> new OrderItemResponse(
                        rs.getObject("id", UUID.class),
                        rs.getObject("product_id", UUID.class),
                        rs.getString("sku"),
                        rs.getString("product_name"),
                        rs.getInt("quantity"),
                        rs.getBigDecimal("unit_price"),
                        rs.getBigDecimal("line_total")),
                orderId);
        return Optional.of(toResponse(heads.get(0), items));
    }

    @Override
    public PagedList<OrderResponse> findOrders(UUID customerId, String status, int page, int pageSize) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (customerId != null) {
            where.append(" AND customer_id = ?");
            params.add(customerId);
        }
        if (status != null) {
            where.append(" AND status = ?");
            params.add(status);
        }

        Integer countObj = jdbc.queryForObject(
                "SELECT COUNT(*)::int FROM orders.orders" + where,
                Integer.class,
                params.toArray());
        int totalCount = countObj != null ? countObj : 0;

        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(pageSize);
        pageParams.add((page - 1) * pageSize);

        List<HeadRow> heads = jdbc.query(
                "SELECT id, order_number, customer_id, customer_name, customer_email, shipping_street, shipping_city, shipping_country, shipping_postal_code, currency, total_amount, status, carrier, tracking_code, rejection_reason, cancellation_reason, created_at_utc, updated_at_utc "
                        + "FROM orders.orders" + where + " ORDER BY created_at_utc DESC LIMIT ? OFFSET ?",
                (rs, n) -> mapHead(rs),
                pageParams.toArray());

        if (heads.isEmpty()) {
            return PagedList.of(List.of(), page, pageSize, totalCount);
        }

        UUID[] orderIds = heads.stream().map(HeadRow::id).toArray(UUID[]::new);
        Map<UUID, List<OrderItemResponse>> byOrder = fetchItemsByOrderIds(orderIds);

        List<OrderResponse> responses = heads.stream()
                .map(h -> toResponse(h, byOrder.getOrDefault(h.id(), List.of())))
                .toList();
        return PagedList.of(responses, page, pageSize, totalCount);
    }

    @Override
    public OrdersOverviewResponse computeOverview() {
        return jdbc.queryForObject(
                "SELECT COUNT(*)::int AS total_orders, "
                        + "COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS pending_count, "
                        + "COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS confirmed_count, "
                        + "COUNT(*) FILTER (WHERE status = 'Shipped')::int AS shipped_count, "
                        + "COUNT(*) FILTER (WHERE status = 'Delivered')::int AS delivered_count, "
                        + "COUNT(*) FILTER (WHERE status IN ('StockRejected', 'Cancelled'))::int AS rejected_cancelled, "
                        + "COALESCE(SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')), 0) AS revenue "
                        + "FROM orders.orders",
                (rs, n) -> new OrdersOverviewResponse(
                        rs.getInt("total_orders"),
                        rs.getInt("pending_count"),
                        rs.getInt("confirmed_count"),
                        rs.getInt("shipped_count"),
                        rs.getInt("delivered_count"),
                        rs.getInt("rejected_cancelled"),
                        rs.getBigDecimal("revenue")));
    }

    private Map<UUID, List<OrderItemResponse>> fetchItemsByOrderIds(UUID[] orderIds) {
        return jdbc.execute((Connection conn) -> {
            Array arr = conn.createArrayOf("uuid", orderIds);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT order_id, id, product_id, sku, product_name, quantity, unit_price, line_total "
                            + "FROM orders.order_items WHERE order_id = ANY(?) ORDER BY sku ASC")) {
                ps.setArray(1, arr);
                try (ResultSet rs = ps.executeQuery()) {
                    Map<UUID, List<OrderItemResponse>> map = new LinkedHashMap<>();
                    while (rs.next()) {
                        UUID oid = rs.getObject("order_id", UUID.class);
                        map.computeIfAbsent(oid, k -> new ArrayList<>()).add(new OrderItemResponse(
                                rs.getObject("id", UUID.class),
                                rs.getObject("product_id", UUID.class),
                                rs.getString("sku"),
                                rs.getString("product_name"),
                                rs.getInt("quantity"),
                                rs.getBigDecimal("unit_price"),
                                rs.getBigDecimal("line_total")));
                    }
                    return map;
                }
            } finally {
                arr.free();
            }
        });
    }

    private static HeadRow mapHead(ResultSet rs) throws SQLException {
        return new HeadRow(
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
                rs.getTimestamp("updated_at_utc").toInstant());
    }

    private static OrderResponse toResponse(HeadRow h, List<OrderItemResponse> items) {
        return new OrderResponse(
                h.id(), h.orderNumber(), h.customerId(), h.customerName(), h.customerEmail(),
                h.street(), h.city(), h.country(), h.postal(), h.currency(), h.totalAmount(),
                h.status(), h.carrier(), h.trackingCode(), h.rejectionReason(), h.cancellationReason(),
                h.createdAtUtc(), h.updatedAtUtc(), items);
    }
}
