package io.orbit.modules.orders.infrastructure.database;

import io.orbit.common.application.PagedList;
import io.orbit.modules.orders.application.abstractions.IOrdersReadQueries;
import io.orbit.modules.orders.application.abstractions.OrderItemRow;
import io.orbit.modules.orders.application.abstractions.OrderRow;
import io.orbit.modules.orders.application.abstractions.OrdersOverviewRow;
import java.math.BigDecimal;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class OrdersReadQueriesJdbc implements IOrdersReadQueries {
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

    public OrdersReadQueriesJdbc(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<OrderRow> findOrderById(UUID orderId) {
        List<HeadRow> heads = jdbc.query(
                "SELECT id, order_number, customer_id, customer_name, customer_email, shipping_street, shipping_city, shipping_country, shipping_postal_code, currency, total_amount, status, carrier, tracking_code, rejection_reason, cancellation_reason, created_at_utc, updated_at_utc "
                        + "FROM orders.orders WHERE id = ?",
                (rs, n) -> mapHead(rs),
                orderId);
        if (heads.isEmpty()) {
            return Optional.empty();
        }
        List<OrderItemRow> items = jdbc.query(
                "SELECT id, product_id, sku, product_name, quantity, unit_price, line_total "
                        + "FROM orders.order_items WHERE order_id = ? ORDER BY sku ASC",
                (rs, n) -> new OrderItemRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("product_id", UUID.class),
                        rs.getString("sku"),
                        rs.getString("product_name"),
                        rs.getInt("quantity"),
                        rs.getBigDecimal("unit_price"),
                        rs.getBigDecimal("line_total")),
                orderId);
        return Optional.of(toOrderRow(heads.get(0), items));
    }

    @Override
    public PagedList<OrderRow> findOrders(UUID customerId, String status, int page, int pageSize) {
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
        Map<UUID, List<OrderItemRow>> byOrder = fetchItemsByOrderIds(orderIds);

        List<OrderRow> responses = heads.stream()
                .map(h -> toOrderRow(h, byOrder.getOrDefault(h.id(), List.of())))
                .toList();
        return PagedList.of(responses, page, pageSize, totalCount);
    }

    @Override
    public OrdersOverviewRow computeOverview(UUID customerId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*)::int AS total_orders, "
                        + "COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS pending_count, "
                        + "COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS confirmed_count, "
                        + "COUNT(*) FILTER (WHERE status = 'Shipped')::int AS shipped_count, "
                        + "COUNT(*) FILTER (WHERE status = 'Delivered')::int AS delivered_count, "
                        + "COUNT(*) FILTER (WHERE status IN ('StockRejected', 'Cancelled'))::int AS rejected_cancelled, "
                        + "COALESCE(SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')), 0) AS revenue "
                        + "FROM orders.orders WHERE CAST(? AS uuid) IS NULL OR customer_id = ?",
                (rs, n) -> new OrdersOverviewRow(
                        rs.getInt("total_orders"),
                        rs.getInt("pending_count"),
                        rs.getInt("confirmed_count"),
                        rs.getInt("shipped_count"),
                        rs.getInt("delivered_count"),
                        rs.getInt("rejected_cancelled"),
                        rs.getBigDecimal("revenue")), customerId, customerId);
    }

    private Map<UUID, List<OrderItemRow>> fetchItemsByOrderIds(UUID[] orderIds) {
        return jdbc.execute((Connection conn) -> {
            Array arr = conn.createArrayOf("uuid", orderIds);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT order_id, id, product_id, sku, product_name, quantity, unit_price, line_total "
                            + "FROM orders.order_items WHERE order_id = ANY(?) ORDER BY sku ASC")) {
                ps.setArray(1, arr);
                try (ResultSet rs = ps.executeQuery()) {
                    Map<UUID, List<OrderItemRow>> map = new LinkedHashMap<>();
                    while (rs.next()) {
                        UUID oid = rs.getObject("order_id", UUID.class);
                        map.computeIfAbsent(oid, k -> new ArrayList<>()).add(new OrderItemRow(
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

    private static OrderRow toOrderRow(HeadRow h, List<OrderItemRow> items) {
        return new OrderRow(
                h.id(), h.orderNumber(), h.customerId(), h.customerName(), h.customerEmail(),
                h.street(), h.city(), h.country(), h.postal(), h.currency(), h.totalAmount(),
                h.status(), h.carrier(), h.trackingCode(), h.rejectionReason(), h.cancellationReason(),
                h.createdAtUtc(), h.updatedAtUtc(), items);
    }
}
