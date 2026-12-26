package io.modularmonolith.modules.inventory.database;

import io.modularmonolith.common.PagedList;
import io.modularmonolith.common.SqlFilters;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class InventoryReadQueries {
    private final JdbcTemplate jdbc;

    public InventoryReadQueries(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
    /** Each item has one status. "Low stock" elsewhere (lowStockOnly, isLowStock) also covers what is out of stock. */
    private static final String STOCK_STATUS = "(CASE WHEN is_discontinued THEN 'Discontinued' "
            + "WHEN quantity_on_hand = quantity_reserved THEN 'OutOfStock' "
            + "WHEN quantity_on_hand - quantity_reserved <= reorder_threshold THEN 'LowStock' ELSE 'InStock' END)";

    private static final String IS_LOW_STOCK =
            "((quantity_on_hand - quantity_reserved) <= reorder_threshold AND NOT is_discontinued)";

    private static SqlFilters stockItemFilters(boolean lowStockOnly, String status, String search) {
        SqlFilters filters = new SqlFilters();
        if (lowStockOnly) {
            filters.and(IS_LOW_STOCK);
        }
        if (status != null) {
            filters.and(STOCK_STATUS + " = ?", status);
        }
        if (search != null) {
            filters.and("(sku || ' ' || product_name) COLLATE pg_c_utf8 ILIKE ?", "%" + search + "%");
        }
        return filters;
    }

    /**
     * One page of stock items and the count of all that match, in one statement: one pooled connection, one round
     * trip and one snapshot. A page past the end still returns the count row, with NULL item columns.
     */
    public PagedList<StockItemResponse> findStockItems(
            boolean lowStockOnly, String status, String search, boolean lowStockFirst, PagedList.Paging paging) {
        SqlFilters filters = stockItemFilters(lowStockOnly, status, search);
        String orderBy = " ORDER BY " + (lowStockFirst ? IS_LOW_STOCK + " DESC, product_name ASC, " : "") + "sku ASC";
        String where = filters.where();
        List<Object> args = new ArrayList<>(List.of(filters.args()));
        args.addAll(List.of(filters.args(paging.pageSize(), paging.offset())));
        int[] totalCount = {0};
        List<StockItemResponse> items = new ArrayList<>();
        jdbc.query(
                "SELECT t.total_count, s.* "
                        + "FROM (SELECT COUNT(*)::int AS total_count FROM inventory.stock_items" + where + ") t "
                        + "LEFT JOIN (SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved, "
                        + "reorder_threshold, is_discontinued, updated_at_utc FROM inventory.stock_items" + where
                        + orderBy + " LIMIT ? OFFSET ?) s ON true" + orderBy,
                (ResultSet rs) -> {
                    totalCount[0] = rs.getInt("total_count");
                    if (rs.getObject("id") != null) {
                        items.add(mapStockItemRow(rs));
                    }
                },
                args.toArray());
        return PagedList.of(items, paging, totalCount[0]);
    }
    public Optional<StockItemResponse> findStockByProductId(UUID productId) {
        List<StockItemResponse> rows = jdbc.query(
                "SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved, reorder_threshold, is_discontinued, updated_at_utc "
                        + "FROM inventory.stock_items WHERE product_id = ?",
                (rs, n) -> mapStockItemRow(rs),
                productId);
        return rows.stream().findFirst();
    }
    public List<StockMovementResponse> findMovements(UUID productId, int limit) {
        SqlFilters filters = new SqlFilters();
        if (productId != null) {
            filters.and("product_id = ?", productId);
        }

        return jdbc.query(
                "SELECT id, product_id, sku, movement_type, quantity_delta, reference, occurred_at_utc FROM inventory.stock_movements"
                        + filters.where() + " ORDER BY occurred_at_utc DESC, sku ASC, movement_type ASC LIMIT ?",
                (rs, n) -> new StockMovementResponse(
                        rs.getObject("id", UUID.class),
                        rs.getObject("product_id", UUID.class),
                        rs.getString("sku"),
                        rs.getString("movement_type"),
                        rs.getInt("quantity_delta"),
                        rs.getString("reference"),
                        rs.getTimestamp("occurred_at_utc").toInstant()),
                filters.args(limit));
    }

    /** The stock totals, and the purchase order totals only for a caller who may read purchase orders. */
    public InventoryOverviewResponse computeOverview(boolean includePurchaseOrders) {
        return jdbc.queryForObject("""
                SELECT s.on_hand, s.reserved, s.on_hand - s.reserved AS available, p.outstanding, p.on_order
                FROM (
                    SELECT COALESCE(SUM(quantity_on_hand), 0)::bigint AS on_hand,
                           COALESCE(SUM(quantity_reserved), 0)::bigint AS reserved
                    FROM inventory.stock_items
                ) s
                LEFT JOIN (
                    SELECT COUNT(*)::int AS outstanding,
                           COALESCE(SUM(ordered_quantity - received_quantity), 0)::bigint AS on_order
                    FROM inventory.purchase_orders
                    WHERE status IN ('Open', 'PartiallyReceived')
                ) p ON ?::boolean
                """, (rs, n) -> new InventoryOverviewResponse(
                        rs.getLong("on_hand"), rs.getLong("reserved"), rs.getLong("available"),
                        rs.getObject("outstanding", Integer.class), rs.getObject("on_order", Long.class)),
                includePurchaseOrders);
    }

    private static final String JOIN_STOCK = "JOIN inventory.stock_items s ON s.product_id = p.product_id";

    private static SqlFilters purchaseOrderFilters(String status, String search) {
        SqlFilters filters = new SqlFilters();
        if ("Outstanding".equals(status)) {
            filters.and("p.status IN ('Open', 'PartiallyReceived')");
        } else if (status != null) {
            filters.and("p.status = ?", status);
        }
        if (search != null) {
            // Match the console label and its original PO- prefix.
            filters.and("(s.sku || ' ' || p.supplier || ' ' || s.product_name || ' PO-' || left(p.id::text, 8) || '-' || right(p.id::text, 8)) COLLATE pg_c_utf8 ILIKE ?",
                    "%" + search + "%");
        }
        return filters;
    }

    public PagedList<PurchaseOrderResponse> findPurchaseOrders(String status, String search, PagedList.Paging paging) {
        SqlFilters filters = purchaseOrderFilters(status, search);
        String where = filters.where();
        String countJoin = search == null ? "" : JOIN_STOCK;
        List<Object> args = new ArrayList<>(List.of(filters.args()));
        args.addAll(List.of(filters.args(paging.pageSize(), paging.offset())));
        int[] totalCount = {0};
        List<PurchaseOrderResponse> items = new ArrayList<>();
        jdbc.query(
                "SELECT t.total_count, po.* FROM (SELECT COUNT(*)::int AS total_count FROM inventory.purchase_orders p "
                        + countJoin + where + ") t LEFT JOIN ("
                        + "SELECT p.id, p.product_id, s.sku, s.product_name, p.supplier, p.ordered_quantity, "
                        + "p.received_quantity, p.status, p.created_at_utc, p.updated_at_utc FROM inventory.purchase_orders p "
                        + JOIN_STOCK + where + " ORDER BY p.created_at_utc DESC, p.id DESC LIMIT ? OFFSET ?) po ON true "
                        + "ORDER BY po.created_at_utc DESC, po.id DESC",
                (ResultSet rs) -> {
                    totalCount[0] = rs.getInt("total_count");
                    if (rs.getObject("id") != null) {
                        items.add(new PurchaseOrderResponse(
                                rs.getObject("id", UUID.class), rs.getObject("product_id", UUID.class),
                                rs.getString("sku"), rs.getString("product_name"), rs.getString("supplier"),
                                rs.getInt("ordered_quantity"), rs.getInt("received_quantity"), rs.getString("status"),
                                rs.getTimestamp("created_at_utc").toInstant(), rs.getTimestamp("updated_at_utc").toInstant()));
                    }
                },
                args.toArray());
        return PagedList.of(items, paging, totalCount[0]);
    }

    private static StockItemResponse mapStockItemRow(ResultSet rs) throws SQLException {
        int onHand = rs.getInt("quantity_on_hand");
        int reserved = rs.getInt("quantity_reserved");
        int available = onHand - reserved;
        int reorder = rs.getInt("reorder_threshold");
        boolean disc = rs.getBoolean("is_discontinued");
        return new StockItemResponse(
                rs.getObject("id", UUID.class),
                rs.getObject("product_id", UUID.class),
                rs.getString("sku"),
                rs.getString("product_name"),
                onHand,
                reserved,
                available,
                reorder,
                available <= reorder && !disc,
                disc,
                rs.getTimestamp("updated_at_utc").toInstant());
    }
}
