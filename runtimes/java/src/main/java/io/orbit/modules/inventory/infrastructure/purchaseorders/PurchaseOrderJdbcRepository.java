package io.orbit.modules.inventory.infrastructure.purchaseorders;

import io.orbit.modules.inventory.domain.purchaseorders.IPurchaseOrderRepository;
import io.orbit.modules.inventory.domain.purchaseorders.PurchaseOrder;
import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class PurchaseOrderJdbcRepository implements IPurchaseOrderRepository {
    private final JdbcTemplate jdbc;

    public PurchaseOrderJdbcRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<PurchaseOrder> lock(UUID id) {
        return jdbc.query("""
                SELECT id, product_id, supplier, ordered_quantity, received_quantity, status, created_at_utc, updated_at_utc
                FROM inventory.purchase_orders WHERE id = ? FOR UPDATE
                """, (rs, n) -> new PurchaseOrder(
                        rs.getObject("id", UUID.class), rs.getObject("product_id", UUID.class), rs.getString("supplier"),
                        rs.getInt("ordered_quantity"), rs.getInt("received_quantity"),
                        PurchaseOrder.Status.valueOf(rs.getString("status")),
                        rs.getTimestamp("created_at_utc").toInstant(), rs.getTimestamp("updated_at_utc").toInstant()),
                id).stream().findFirst();
    }

    @Override
    public void insert(PurchaseOrder order) {
        jdbc.update("""
                INSERT INTO inventory.purchase_orders
                    (id, product_id, supplier, ordered_quantity, received_quantity, status, created_at_utc, updated_at_utc)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, order.id(), order.productId(), order.supplier(), order.orderedQuantity(), order.receivedQuantity(),
                order.status().name(), Timestamp.from(order.createdAtUtc()), Timestamp.from(order.updatedAtUtc()));
    }

    @Override
    public void update(PurchaseOrder order) {
        jdbc.update("UPDATE inventory.purchase_orders SET received_quantity = ?, status = ?, updated_at_utc = ? WHERE id = ?",
                order.receivedQuantity(), order.status().name(), Timestamp.from(order.updatedAtUtc()), order.id());
    }

    @Override
    public Optional<Integer> receiptQuantity(UUID orderId, String reference) {
        return jdbc.queryForList("""
                SELECT quantity FROM inventory.purchase_order_receipts
                WHERE purchase_order_id = ? AND receipt_reference = ?
                """, Integer.class, orderId, reference).stream().findFirst();
    }

    @Override
    public void recordReceipt(UUID orderId, String reference, int quantity) {
        jdbc.update("INSERT INTO inventory.purchase_order_receipts (purchase_order_id, receipt_reference, quantity) VALUES (?, ?, ?)",
                orderId, reference, quantity);
    }
}
