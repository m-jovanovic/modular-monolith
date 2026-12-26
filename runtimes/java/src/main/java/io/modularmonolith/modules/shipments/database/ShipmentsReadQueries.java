package io.modularmonolith.modules.shipments.database;

import io.modularmonolith.common.PagedList;
import io.modularmonolith.common.SqlFilters;
import io.modularmonolith.common.TableScans;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class ShipmentsReadQueries {
    private record HeadRow(
            UUID id,
            String shipmentNumber,
            UUID orderId,
            String orderNumber,
            String recipientName,
            String street,
            String city,
            String country,
            String postal,
            String status,
            String carrier,
            String trackingCode,
            Instant createdAtUtc,
            Instant dispatchedAtUtc,
            Instant deliveredAtUtc) {
    }

    private final JdbcTemplate jdbc;

    public ShipmentsReadQueries(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
    /**
     * Joined after a shipment row source {@code s}: its lines as one array per column, in SKU order, so a read
     * returns the shipments and their lines in one statement. No lines (or no page row) yields NULLs.
     */
    private static final String ITEMS_LATERAL = """
             LEFT JOIN LATERAL (
                SELECT array_agg(si.id ORDER BY si.sku) AS item_ids,
                       array_agg(si.product_id ORDER BY si.sku) AS item_product_ids,
                       array_agg(si.sku ORDER BY si.sku) AS item_skus,
                       array_agg(si.product_name ORDER BY si.sku) AS item_product_names,
                       array_agg(si.quantity ORDER BY si.sku) AS item_quantities
                FROM shipments.shipment_items si
                WHERE si.shipment_id = s.id
            ) i ON true""";

    private static final String HEAD_COLUMNS = "s.id, s.shipment_number, s.order_id, s.order_number, s.recipient_name, s.shipping_street, s.shipping_city, s.shipping_country, s.shipping_postal_code, s.status, s.carrier, s.tracking_code, s.created_at_utc, s.dispatched_at_utc, s.delivered_at_utc";

    public PagedList<ShipmentRow> findShipments(String status, UUID customerId, String search, int page, int pageSize) {
        SqlFilters filters = new SqlFilters();
        if (customerId != null) {
            filters.and("customer_id = ?", customerId);
        }
        if (status != null) {
            filters.and("status = ?", status);
        }
        if (search != null) {
            filters.and("(order_number || ' ' || shipment_number || ' ' || recipient_name) COLLATE pg_c_utf8 ILIKE ?", "%" + search + "%");
        }
        String where = filters.where();

        // The count, the page and its lines in one statement: one pooled connection, one round trip and one
        // snapshot. A page past the end still returns the count row, with NULL shipment columns.
        int[] totalCount = {0};
        List<ShipmentRow> shipments = new ArrayList<>();
        Object[] whereArgs = filters.args();
        Object[] args = new Object[whereArgs.length * 2 + 2];
        System.arraycopy(whereArgs, 0, args, 0, whereArgs.length);
        System.arraycopy(whereArgs, 0, args, whereArgs.length, whereArgs.length);
        args[args.length - 2] = pageSize;
        args[args.length - 1] = (long) (page - 1) * pageSize;
        String sql = "SELECT t.total_count, " + HEAD_COLUMNS + ", i.* "
                + "FROM (SELECT COUNT(*)::int AS total_count FROM shipments.shipments" + where + ") t "
                + "LEFT JOIN (SELECT * FROM shipments.shipments" + where
                + " ORDER BY created_at_utc DESC, id DESC LIMIT ? OFFSET ?) s ON true";
        if (search != null) {
            // No index serves a search, so it reads every row that the other filters leave. It does that once, for the
            // count and the page together. A page query of its own would walk the rows newest first until the page is
            // full, which is much slower than a parallel scan when few rows match.
            sql = """
                    SELECT t.total_count, %s, i.*
                    FROM (
                        SELECT COUNT(*)::int AS total_count, array_agg(id ORDER BY created_at_utc DESC, id DESC) AS ids
                        FROM shipments.shipments%s
                    ) t
                    LEFT JOIN LATERAL (
                        SELECT * FROM shipments.shipments WHERE id = ANY(ARRAY(SELECT unnest(t.ids) LIMIT ? OFFSET ?))
                    ) s ON true""".formatted(HEAD_COLUMNS, where);
            args = filters.args(pageSize, (long) (page - 1) * pageSize);
        }
        String statement = sql + ITEMS_LATERAL
                + " ORDER BY s.created_at_utc DESC, s.id DESC";
        Object[] values = args;
        Runnable read = () -> jdbc.query(
                statement,
                (ResultSet rs) -> {
                    totalCount[0] = rs.getInt("total_count");
                    if (rs.getObject("id") != null) {
                        shipments.add(toRow(mapHead(rs), mapItems(rs)));
                    }
                },
                values);
        if (search != null && customerId == null) {
            TableScans.run(read);
        } else {
            read.run();
        }
        return PagedList.of(shipments, page, pageSize, totalCount[0]);
    }
    public Optional<ShipmentRow> findShipmentById(UUID shipmentId, UUID customerId) {
        SqlFilters filters = new SqlFilters().and("s.id = ?", shipmentId);
        if (customerId != null) {
            filters.and("s.customer_id = ?", customerId);
        }
        List<ShipmentRow> rows = jdbc.query(
                "SELECT " + HEAD_COLUMNS + ", i.* FROM shipments.shipments s" + ITEMS_LATERAL + filters.where(),
                (rs, n) -> toRow(mapHead(rs), mapItems(rs)),
                filters.args());
        return rows.stream().findFirst();
    }

    /** The lines {@link #ITEMS_LATERAL} aggregated onto the current row. */
    private static List<ShipmentItemRow> mapItems(ResultSet rs) throws SQLException {
        Array ids = rs.getArray("item_ids");
        if (ids == null) {
            return List.of();
        }
        UUID[] itemIds = (UUID[]) ids.getArray();
        UUID[] productIds = (UUID[]) rs.getArray("item_product_ids").getArray();
        String[] skus = (String[]) rs.getArray("item_skus").getArray();
        String[] productNames = (String[]) rs.getArray("item_product_names").getArray();
        Integer[] quantities = (Integer[]) rs.getArray("item_quantities").getArray();
        List<ShipmentItemRow> items = new ArrayList<>(itemIds.length);
        for (int k = 0; k < itemIds.length; k++) {
            items.add(new ShipmentItemRow(itemIds[k], productIds[k], skus[k], productNames[k], quantities[k]));
        }
        return items;
    }

    private static HeadRow mapHead(ResultSet rs) throws SQLException {
        Timestamp disp = rs.getTimestamp("dispatched_at_utc");
        Timestamp deliv = rs.getTimestamp("delivered_at_utc");
        return new HeadRow(
                rs.getObject("id", UUID.class),
                rs.getString("shipment_number"),
                rs.getObject("order_id", UUID.class),
                rs.getString("order_number"),
                rs.getString("recipient_name"),
                rs.getString("shipping_street"),
                rs.getString("shipping_city"),
                rs.getString("shipping_country"),
                rs.getString("shipping_postal_code"),
                rs.getString("status"),
                rs.getString("carrier"),
                rs.getString("tracking_code"),
                rs.getTimestamp("created_at_utc").toInstant(),
                disp != null ? disp.toInstant() : null,
                deliv != null ? deliv.toInstant() : null);
    }

    private static ShipmentRow toRow(HeadRow h, List<ShipmentItemRow> items) {
        return new ShipmentRow(
                h.id(), h.shipmentNumber(), h.orderId(), h.orderNumber(), h.recipientName(),
                h.street(), h.city(), h.country(), h.postal(), h.status(), h.carrier(), h.trackingCode(),
                h.createdAtUtc(), h.dispatchedAtUtc(), h.deliveredAtUtc(), items);
    }
}
