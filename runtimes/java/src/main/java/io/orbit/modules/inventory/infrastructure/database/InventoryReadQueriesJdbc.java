package io.orbit.modules.inventory.infrastructure.database;

import io.orbit.modules.inventory.application.abstractions.IInventoryReadQueries;
import io.orbit.modules.inventory.application.abstractions.StockItemRow;
import io.orbit.modules.inventory.application.abstractions.StockMovementRow;
import io.orbit.modules.inventory.application.purchaseorders.listorders.PurchaseOrderResponse;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class InventoryReadQueriesJdbc implements IInventoryReadQueries {
    private final JdbcTemplate jdbc;

    public InventoryReadQueriesJdbc(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<StockItemRow> findStockItems(boolean lowStockOnly) {
        String sql = "SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved, reorder_threshold, is_discontinued, updated_at_utc "
                + "FROM inventory.stock_items"
                + (lowStockOnly ? " WHERE ((quantity_on_hand - quantity_reserved) <= reorder_threshold AND NOT is_discontinued)" : "")
                + " ORDER BY sku ASC";
        return jdbc.query(sql, (rs, n) -> mapStockItemRow(rs));
    }

    @Override
    public Optional<StockItemRow> findStockByProductId(UUID productId) {
        List<StockItemRow> rows = jdbc.query(
                "SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved, reorder_threshold, is_discontinued, updated_at_utc "
                        + "FROM inventory.stock_items WHERE product_id = ?",
                (rs, n) -> mapStockItemRow(rs),
                productId);
        return rows.stream().findFirst();
    }

    @Override
    public List<StockMovementRow> findMovements(UUID productId, int limit) {
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(
                "SELECT id, product_id, sku, movement_type, quantity_delta, reference, occurred_at_utc FROM inventory.stock_movements");
        if (productId != null) {
            sql.append(" WHERE product_id = ?");
            params.add(productId);
        }
        sql.append(" ORDER BY occurred_at_utc DESC LIMIT ?");
        params.add(limit);

        return jdbc.query(
                sql.toString(),
                (rs, n) -> new StockMovementRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("product_id", UUID.class),
                        rs.getString("sku"),
                        rs.getString("movement_type"),
                        rs.getInt("quantity_delta"),
                        rs.getString("reference"),
                        rs.getTimestamp("occurred_at_utc").toInstant()),
                params.toArray());
    }

    @Override
    public List<PurchaseOrderResponse> findPurchaseOrders() {
        return jdbc.query("""
                SELECT p.id, p.product_id, s.sku, s.product_name, p.supplier, p.ordered_quantity,
                       p.received_quantity, p.status, p.created_at_utc, p.updated_at_utc
                FROM inventory.purchase_orders p
                JOIN inventory.stock_items s ON s.product_id = p.product_id
                ORDER BY p.created_at_utc DESC, p.id DESC
                """, (rs, n) -> new PurchaseOrderResponse(
                        rs.getObject("id", UUID.class), rs.getObject("product_id", UUID.class),
                        rs.getString("sku"), rs.getString("product_name"), rs.getString("supplier"),
                        rs.getInt("ordered_quantity"), rs.getInt("received_quantity"), rs.getString("status"),
                        rs.getTimestamp("created_at_utc").toInstant(), rs.getTimestamp("updated_at_utc").toInstant()));
    }

    private static StockItemRow mapStockItemRow(ResultSet rs) throws SQLException {
        int onHand = rs.getInt("quantity_on_hand");
        int reserved = rs.getInt("quantity_reserved");
        int available = onHand - reserved;
        int reorder = rs.getInt("reorder_threshold");
        boolean disc = rs.getBoolean("is_discontinued");
        return new StockItemRow(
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
