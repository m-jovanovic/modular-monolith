package io.modularmonolith.modules.shipments.database;

import io.modularmonolith.common.outbox.ModuleOutboxSupport;
import io.modularmonolith.modules.shipments.domain.shipments.Shipment;
import io.modularmonolith.modules.shipments.domain.shipments.ShipmentStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** The shipments module's database: its transaction boundary, aggregate persistence and outbox writes. */
public final class ShipmentsDb {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactionTemplate;
    private final ModuleOutboxSupport outbox;

    public ShipmentsDb(JdbcTemplate jdbc, TransactionTemplate transactionTemplate, ModuleOutboxSupport outbox) {
        this.jdbc = jdbc;
        this.transactionTemplate = transactionTemplate;
        this.outbox = outbox;
    }

    public <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }

    // ---- Shipment ----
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
            Instant updatedAtUtc,
            Instant dispatchedAtUtc,
            Instant deliveredAtUtc) {
    }


    public void lockOrder(UUID orderId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(CAST(? AS text), 0))",
                rs -> { }, orderId);
    }
    public boolean isCancelled(UUID orderId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM shipments.cancelled_orders WHERE order_id = ?)", Boolean.class, orderId));
    }
    public void recordCancellation(UUID orderId) {
        jdbc.update("INSERT INTO shipments.cancelled_orders (order_id) VALUES (?) ON CONFLICT DO NOTHING", orderId);
    }
    public Optional<Shipment> getById(UUID id) {
        List<HeadRow> heads = jdbc.query(
                "SELECT id, shipment_number, order_id, order_number, recipient_name, shipping_street, shipping_city, shipping_country, shipping_postal_code, status, carrier, tracking_code, created_at_utc, updated_at_utc, dispatched_at_utc, delivered_at_utc "
                        + "FROM shipments.shipments WHERE id = ?",
                (rs, n) -> mapHead(rs),
                id);
        return loadDomainShipment(heads);
    }
    public Optional<Shipment> getByOrderId(UUID orderId) {
        List<HeadRow> heads = jdbc.query(
                "SELECT id, shipment_number, order_id, order_number, recipient_name, shipping_street, shipping_city, shipping_country, shipping_postal_code, status, carrier, tracking_code, created_at_utc, updated_at_utc, dispatched_at_utc, delivered_at_utc "
                        + "FROM shipments.shipments WHERE order_id = ?",
                (rs, n) -> mapHead(rs),
                orderId);
        return loadDomainShipment(heads);
    }

    private Optional<Shipment> loadDomainShipment(List<HeadRow> heads) {
        if (heads.isEmpty()) {
            return Optional.empty();
        }
        HeadRow h = heads.get(0);
        List<Shipment.ShipmentItem> items = jdbc.query(
                "SELECT id, shipment_id, product_id, sku, product_name, quantity "
                        + "FROM shipments.shipment_items WHERE shipment_id = ? ORDER BY sku ASC",
                (rs, n) -> new Shipment.ShipmentItem(
                        rs.getObject("id", UUID.class),
                        rs.getObject("shipment_id", UUID.class),
                        rs.getObject("product_id", UUID.class),
                        rs.getString("sku"),
                        rs.getString("product_name"),
                        rs.getInt("quantity")),
                h.id());
        return Optional.of(Shipment.rehydrate(
                h.id(), h.shipmentNumber(), h.orderId(), h.orderNumber(), h.recipientName(),
                h.street(), h.city(), h.country(), h.postal(),
                ShipmentStatus.valueOf(h.status()), h.carrier(), h.trackingCode(),
                h.createdAtUtc(), h.updatedAtUtc(), h.dispatchedAtUtc(), h.deliveredAtUtc(), items));
    }
    public void insert(Shipment s, UUID customerId) {
        jdbc.update(
                "INSERT INTO shipments.shipments (customer_id, id, shipment_number, order_id, order_number, recipient_name, shipping_street, shipping_city, shipping_country, shipping_postal_code, status, carrier, tracking_code, created_at_utc, updated_at_utc, dispatched_at_utc, delivered_at_utc) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                customerId, s.id(), s.shipmentNumber(), s.orderId(), s.orderNumber(), s.recipientName(),
                s.shippingStreet(), s.shippingCity(), s.shippingCountry(), s.shippingPostalCode(),
                s.status().name(), s.carrier(), s.trackingCode(),
                Timestamp.from(s.createdAtUtc()), Timestamp.from(s.updatedAtUtc()),
                s.dispatchedAtUtc() != null ? Timestamp.from(s.dispatchedAtUtc()) : null,
                s.deliveredAtUtc() != null ? Timestamp.from(s.deliveredAtUtc()) : null);
        for (Shipment.ShipmentItem i : s.items()) {
            jdbc.update(
                    "INSERT INTO shipments.shipment_items (id, shipment_id, product_id, sku, product_name, quantity) VALUES (?, ?, ?, ?, ?, ?)",
                    i.id(), i.shipmentId(), i.productId(), i.sku(), i.productName(), i.quantity());
        }
        outbox.persistDomainEvents(List.of(s));
    }
    public void update(Shipment s) {
        jdbc.update(
                "UPDATE shipments.shipments SET status = ?, carrier = ?, tracking_code = ?, updated_at_utc = ?, dispatched_at_utc = ?, delivered_at_utc = ? WHERE id = ?",
                s.status().name(),
                s.carrier(),
                s.trackingCode(),
                Timestamp.from(s.updatedAtUtc()),
                s.dispatchedAtUtc() != null ? Timestamp.from(s.dispatchedAtUtc()) : null,
                s.deliveredAtUtc() != null ? Timestamp.from(s.deliveredAtUtc()) : null,
                s.id());
        outbox.persistDomainEvents(List.of(s));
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
                rs.getTimestamp("updated_at_utc").toInstant(),
                disp != null ? disp.toInstant() : null,
                deliv != null ? deliv.toInstant() : null);
    }
}
