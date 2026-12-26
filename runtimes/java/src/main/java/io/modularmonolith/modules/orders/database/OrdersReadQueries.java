package io.modularmonolith.modules.orders.database;

import io.modularmonolith.common.PagedList;
import io.modularmonolith.common.SqlFilters;
import io.modularmonolith.common.TableScans;
import java.math.BigDecimal;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class OrdersReadQueries {
    private final JdbcTemplate jdbc;

    public OrdersReadQueries(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
    /**
     * Joined after an order row source {@code o}: its lines as one array per column, in SKU order, so a read returns
     * the orders and their lines in one statement. No lines (or no page row) yields NULLs.
     */
    private static final String ITEMS_LATERAL = """
             LEFT JOIN LATERAL (
                SELECT array_agg(oi.id ORDER BY oi.sku) AS item_ids,
                       array_agg(oi.product_id ORDER BY oi.sku) AS item_product_ids,
                       array_agg(oi.sku ORDER BY oi.sku) AS item_skus,
                       array_agg(oi.product_name ORDER BY oi.sku) AS item_product_names,
                       array_agg(oi.quantity ORDER BY oi.sku) AS item_quantities,
                       array_agg(oi.unit_price ORDER BY oi.sku) AS item_unit_prices,
                       array_agg(oi.line_total ORDER BY oi.sku) AS item_line_totals
                FROM orders.order_items oi
                WHERE oi.order_id = o.id
            ) i ON true""";

    private static final String HEAD_COLUMNS = "o.id, o.order_number, o.customer_id, o.customer_name, o.customer_email, o.shipping_street, o.shipping_city, o.shipping_country, o.shipping_postal_code, o.currency, o.total_amount, o.status, o.carrier, o.tracking_code, o.rejection_reason, o.cancellation_reason, o.created_at_utc, o.updated_at_utc";

    public Optional<OrderResponse> findOrderById(UUID orderId, UUID customerId) {
        SqlFilters filters = new SqlFilters().and("o.id = ?", orderId);
        if (customerId != null) {
            filters.and("o.customer_id = ?", customerId);
        }
        List<OrderResponse> rows = jdbc.query(
                "SELECT " + HEAD_COLUMNS + ", i.* FROM orders.orders o" + ITEMS_LATERAL + filters.where(),
                (rs, n) -> mapOrder(rs),
                filters.args());
        return rows.stream().findFirst();
    }
    public PagedList<OrderResponse> findOrders(UUID customerId, String status, String search, int page, int pageSize) {
        SqlFilters filters = new SqlFilters();
        if (customerId != null) {
            filters.and("customer_id = ?", customerId);
        }
        if (status != null) {
            filters.and("status = ?", status);
        }
        if (search != null) {
            filters.and("(order_number || ' ' || customer_name || ' ' || customer_email) COLLATE pg_c_utf8 ILIKE ?", "%" + search + "%");
        }
        String where = filters.where();

        // The count, the page and its lines in one statement: one pooled connection, one round trip and one
        // snapshot. A page past the end still returns the count row, with NULL order columns.
        int[] totalCount = {0};
        List<OrderResponse> orders = new ArrayList<>();
        String sql = "SELECT t.total_count, " + HEAD_COLUMNS + ", i.* "
                + "FROM (SELECT COUNT(*)::int AS total_count FROM orders.orders" + where + ") t "
                + "LEFT JOIN (SELECT * FROM orders.orders" + where
                + " ORDER BY created_at_utc DESC, id DESC LIMIT ? OFFSET ?) o ON true";
        if (search != null) {
            // No index serves a search, so it reads every row that the other filters leave. It does that once, for the
            // count and the page together. A page query of its own would walk the rows newest first until the page is
            // full, which is much slower than a parallel scan when few rows match.
            sql = """
                    SELECT t.total_count, %s, i.*
                    FROM (
                        SELECT COUNT(*)::int AS total_count, array_agg(id ORDER BY created_at_utc DESC, id DESC) AS ids
                        FROM orders.orders%s
                    ) t
                    LEFT JOIN LATERAL (
                        SELECT * FROM orders.orders WHERE id = ANY(ARRAY(SELECT unnest(t.ids) LIMIT ? OFFSET ?))
                    ) o ON true""".formatted(HEAD_COLUMNS, where);
        }
        String statement = sql + ITEMS_LATERAL
                + " ORDER BY o.created_at_utc DESC, o.id DESC";
        Object[] values = search == null
                ? filters.countAndPageArgs(page, pageSize)
                : filters.args(pageSize, (long) (page - 1) * pageSize);
        Runnable read = () -> jdbc.query(
                statement,
                (ResultSet rs) -> {
                    totalCount[0] = rs.getInt("total_count");
                    if (rs.getObject("id") != null) {
                        orders.add(mapOrder(rs));
                    }
                },
                values);
        if (search != null && customerId == null) {
            TableScans.run(read);
        } else {
            read.run();
        }
        return PagedList.of(orders, page, pageSize, totalCount[0]);
    }
    public OrdersOverviewResponse computeOverview(UUID customerId) {
        SqlFilters filters = new SqlFilters();
        if (customerId != null) {
            filters.and("customer_id = ?", customerId);
        }
        int[] counts = new int[6];
        List<CurrencyAmountResponse> revenue = new ArrayList<>();
        // One row per currency, so the counts and the revenue come out of one pass over the orders.
        jdbc.query(
                "SELECT currency, "
                        + "COUNT(*)::int, "
                        + "COUNT(*) FILTER (WHERE status = 'PendingStock')::int, "
                        + "COUNT(*) FILTER (WHERE status = 'Confirmed')::int, "
                        + "COUNT(*) FILTER (WHERE status = 'Shipped')::int, "
                        + "COUNT(*) FILTER (WHERE status = 'Delivered')::int, "
                        + "COUNT(*) FILTER (WHERE status IN ('StockRejected', 'CancellationPending', 'Cancelled'))::int, "
                        + "SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')) "
                        + "FROM orders.orders" + filters.where() + " GROUP BY currency ORDER BY currency",
                (ResultSet rs) -> {
                    for (int k = 0; k < counts.length; k++) {
                        counts[k] += rs.getInt(k + 2);
                    }
                    BigDecimal amount = rs.getBigDecimal(8);
                    if (amount != null) {
                        revenue.add(new CurrencyAmountResponse(rs.getString(1), amount));
                    }
                },
                filters.args());
        return new OrdersOverviewResponse(counts[0], counts[1], counts[2], counts[3], counts[4], counts[5], List.copyOf(revenue));
    }

    /** The lines {@link #ITEMS_LATERAL} aggregated onto the current row. */
    private static List<OrderItemResponse> mapItems(ResultSet rs) throws SQLException {
        Array ids = rs.getArray("item_ids");
        if (ids == null) {
            return List.of();
        }
        UUID[] itemIds = (UUID[]) ids.getArray();
        UUID[] productIds = (UUID[]) rs.getArray("item_product_ids").getArray();
        String[] skus = (String[]) rs.getArray("item_skus").getArray();
        String[] productNames = (String[]) rs.getArray("item_product_names").getArray();
        Integer[] quantities = (Integer[]) rs.getArray("item_quantities").getArray();
        BigDecimal[] unitPrices = (BigDecimal[]) rs.getArray("item_unit_prices").getArray();
        BigDecimal[] lineTotals = (BigDecimal[]) rs.getArray("item_line_totals").getArray();
        List<OrderItemResponse> items = new ArrayList<>(itemIds.length);
        for (int k = 0; k < itemIds.length; k++) {
            items.add(new OrderItemResponse(
                    itemIds[k], productIds[k], skus[k], productNames[k], quantities[k], unitPrices[k], lineTotals[k]));
        }
        return List.copyOf(items);
    }

    private static OrderResponse mapOrder(ResultSet rs) throws SQLException {
        return new OrderResponse(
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
                rs.getTimestamp("updated_at_utc").toInstant(),
                mapItems(rs));
    }
}
