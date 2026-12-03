package io.orbit.modules.inventory.infrastructure;

import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.modules.inventory.application.InventoryContracts.IInventoryReadQueries;
import io.orbit.modules.inventory.application.InventoryContracts.StockItemResponse;
import io.orbit.modules.inventory.application.InventoryContracts.StockMovementResponse;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.IStockRepository;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.ReservationStatus;
import io.orbit.modules.inventory.domain.StockItem;
import io.orbit.modules.inventory.domain.StockMovement;
import io.orbit.modules.inventory.domain.StockReservation;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

final class InventoryJdbcStore implements IStockRepository, IInventoryReadQueries {
    private final JdbcTemplate jdbc;
    private final ModuleOutboxSupport outbox;

    InventoryJdbcStore(JdbcTemplate jdbc, ModuleOutboxSupport outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    @Override
    public Optional<StockItem> getByProductId(UUID productId) {
        List<StockItem> rows = jdbc.query(
                "SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved, reorder_threshold, is_discontinued, updated_at_utc "
                        + "FROM inventory.stock_items WHERE product_id = ?",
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
    public Optional<StockReservation> getReservationByOrderId(UUID orderId) {
        record Head(
                UUID id,
                UUID orderId,
                String orderNumber,
                String recipientName,
                String street,
                String city,
                String country,
                String postal,
                ReservationStatus status,
                String reason,
                java.time.Instant created,
                java.time.Instant updated) {
        }
        List<Head> heads = jdbc.query(
                "SELECT id, order_id, order_number, recipient_name, shipping_street, shipping_city, shipping_country, shipping_postal_code, status, rejection_reason, created_at_utc, updated_at_utc "
                        + "FROM inventory.stock_reservations WHERE order_id = ?",
                (rs, n) -> new Head(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getString("order_number"),
                        rs.getString("recipient_name"),
                        rs.getString("shipping_street"),
                        rs.getString("shipping_city"),
                        rs.getString("shipping_country"),
                        rs.getString("shipping_postal_code"),
                        ReservationStatus.valueOf(rs.getString("status")),
                        rs.getString("rejection_reason"),
                        rs.getTimestamp("created_at_utc").toInstant(),
                        rs.getTimestamp("updated_at_utc").toInstant()),
                orderId);
        if (heads.isEmpty()) {
            return Optional.empty();
        }
        Head h = heads.get(0);
        List<StockReservation.ReservationLine> lines = jdbc.query(
                "SELECT id, stock_reservation_id, product_id, sku, product_name, quantity "
                        + "FROM inventory.stock_reservation_lines WHERE stock_reservation_id = ?",
                (rs, n) -> new StockReservation.ReservationLine(
                        rs.getObject("id", UUID.class),
                        rs.getObject("stock_reservation_id", UUID.class),
                        rs.getObject("product_id", UUID.class),
                        rs.getString("sku"),
                        rs.getString("product_name"),
                        rs.getInt("quantity")),
                h.id());
        return Optional.of(StockReservation.rehydrate(
                h.id(), h.orderId(), h.orderNumber(), h.recipientName(),
                h.street(), h.city(), h.country(), h.postal(),
                h.status(), h.reason(), h.created(), h.updated(), lines));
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

    @Override
    public void insertReservation(StockReservation r) {
        jdbc.update(
                "INSERT INTO inventory.stock_reservations (id, order_id, order_number, recipient_name, shipping_street, shipping_city, shipping_country, shipping_postal_code, status, rejection_reason, created_at_utc, updated_at_utc) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                r.id(), r.orderId(), r.orderNumber(), r.recipientName(),
                r.shippingStreet(), r.shippingCity(), r.shippingCountry(), r.shippingPostalCode(),
                r.status().name(), r.rejectionReason(),
                Timestamp.from(r.createdAtUtc()), Timestamp.from(r.updatedAtUtc()));
        for (StockReservation.ReservationLine l : r.lines()) {
            jdbc.update(
                    "INSERT INTO inventory.stock_reservation_lines (id, stock_reservation_id, product_id, sku, product_name, quantity) VALUES (?, ?, ?, ?, ?, ?)",
                    l.id(), l.stockReservationId(), l.productId(), l.sku(), l.productName(), l.quantity());
        }
        outbox.persistDomainEvents(List.of(r));
    }

    @Override
    public void updateReservation(StockReservation r) {
        jdbc.update(
                "UPDATE inventory.stock_reservations SET status = ?, rejection_reason = ?, updated_at_utc = ? WHERE id = ?",
                r.status().name(), r.rejectionReason(), Timestamp.from(r.updatedAtUtc()), r.id());
        outbox.persistDomainEvents(List.of(r));
    }

    @Override
    public List<StockItemResponse> findStockItems(boolean lowStockOnly) {
        String sql = "SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved, reorder_threshold, is_discontinued, updated_at_utc "
                + "FROM inventory.stock_items"
                + (lowStockOnly ? " WHERE ((quantity_on_hand - quantity_reserved) <= reorder_threshold AND NOT is_discontinued)" : "")
                + " ORDER BY sku ASC";
        return jdbc.query(sql, (rs, n) -> mapStockItemResponse(rs));
    }

    @Override
    public Optional<StockItemResponse> findStockByProductId(UUID productId) {
        List<StockItemResponse> rows = jdbc.query(
                "SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved, reorder_threshold, is_discontinued, updated_at_utc "
                        + "FROM inventory.stock_items WHERE product_id = ?",
                (rs, n) -> mapStockItemResponse(rs),
                productId);
        return rows.stream().findFirst();
    }

    @Override
    public List<StockMovementResponse> findMovements(UUID productId, int limit) {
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
                (rs, n) -> new StockMovementResponse(
                        rs.getObject("id", UUID.class),
                        rs.getObject("product_id", UUID.class),
                        rs.getString("sku"),
                        rs.getString("movement_type"),
                        rs.getInt("quantity_delta"),
                        rs.getString("reference"),
                        rs.getTimestamp("occurred_at_utc").toInstant()),
                params.toArray());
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

    private static StockItemResponse mapStockItemResponse(ResultSet rs) throws SQLException {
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
