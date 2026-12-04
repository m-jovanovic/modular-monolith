package io.orbit.modules.inventory.infrastructure.stock;

import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.modules.inventory.domain.stock.IStockRepository;
import io.orbit.modules.inventory.domain.stock.StockItem;
import io.orbit.modules.inventory.domain.stock.StockMovement;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class StockJdbcRepository implements IStockRepository {
    private final JdbcTemplate jdbc;
    private final ModuleOutboxSupport outbox;

    public StockJdbcRepository(JdbcTemplate jdbc, ModuleOutboxSupport outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    @Override
    public Optional<StockItem> getByProductId(UUID productId) {
        List<StockItem> rows = jdbc.query(
                "SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved, reorder_threshold, is_discontinued, updated_at_utc "
                        + "FROM inventory.stock_items WHERE product_id = ? FOR UPDATE",
                (rs, n) -> mapStockItem(rs),
                productId);
        return rows.stream().findFirst();
    }

    @Override
    public Map<UUID, StockItem> getByProductIdsForUpdate(Collection<UUID> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return Map.of();
        }
        UUID[] ordered = productIds.stream().distinct().sorted().toArray(UUID[]::new);
        return jdbc.execute((Connection conn) -> {
            Array arr = conn.createArrayOf("uuid", ordered);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved, reorder_threshold, is_discontinued, updated_at_utc, xmin::text "
                            + "FROM inventory.stock_items WHERE product_id = ANY(?) ORDER BY product_id FOR UPDATE")) {
                ps.setArray(1, arr);
                try (ResultSet rs = ps.executeQuery()) {
                    Map<UUID, StockItem> locked = new LinkedHashMap<>();
                    while (rs.next()) {
                        StockItem item = mapStockItem(rs);
                        locked.put(item.productId(), item);
                    }
                    return locked;
                }
            } finally {
                arr.free();
            }
        });
    }

    @Override
    public void insertStockItem(StockItem i) {
        jdbc.update(
                "INSERT INTO inventory.stock_items (id, product_id, sku, product_name, quantity_on_hand, quantity_reserved, reorder_threshold, is_discontinued, updated_at_utc) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                i.id(), i.productId(), i.sku(), i.productName(), i.quantityOnHand(), i.quantityReserved(),
                i.reorderThreshold(), i.isDiscontinued(), Timestamp.from(i.updatedAtUtc()));
        outbox.persistDomainEvents(List.of(i));
    }

    @Override
    public void updateStockItem(StockItem i) {
        jdbc.update(
                "UPDATE inventory.stock_items SET quantity_on_hand = ?, quantity_reserved = ?, reorder_threshold = ?, is_discontinued = ?, updated_at_utc = ? WHERE id = ?",
                i.quantityOnHand(), i.quantityReserved(), i.reorderThreshold(), i.isDiscontinued(),
                Timestamp.from(i.updatedAtUtc()), i.id());
        outbox.persistDomainEvents(List.of(i));
    }

    @Override
    public void insertMovement(StockMovement m) {
        jdbc.update(
                "INSERT INTO inventory.stock_movements (id, stock_item_id, product_id, sku, movement_type, quantity_delta, reference, occurred_at_utc) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                m.id(), m.stockItemId(), m.productId(), m.sku(), m.movementType().name(),
                m.quantityDelta(), m.reference(), Timestamp.from(m.occurredAtUtc()));
        outbox.persistDomainEvents(List.of(m));
    }

    private static StockItem mapStockItem(ResultSet rs) throws SQLException {
        return StockItem.rehydrate(
                rs.getObject("id", UUID.class),
                rs.getObject("product_id", UUID.class),
                rs.getString("sku"),
                rs.getString("product_name"),
                rs.getInt("quantity_on_hand"),
                rs.getInt("quantity_reserved"),
                rs.getInt("reorder_threshold"),
                rs.getBoolean("is_discontinued"),
                rs.getTimestamp("updated_at_utc").toInstant());
    }
}
