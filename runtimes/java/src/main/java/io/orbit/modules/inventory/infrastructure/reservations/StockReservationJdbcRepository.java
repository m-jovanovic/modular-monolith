package io.orbit.modules.inventory.infrastructure.reservations;

import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.modules.inventory.domain.reservations.IStockReservationRepository;
import io.orbit.modules.inventory.domain.reservations.ReservationStatus;
import io.orbit.modules.inventory.domain.reservations.StockReservation;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class StockReservationJdbcRepository implements IStockReservationRepository {
    private final JdbcTemplate jdbc;
    private final ModuleOutboxSupport outbox;

    public StockReservationJdbcRepository(JdbcTemplate jdbc, ModuleOutboxSupport outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    @Override
    public void lockOrder(UUID orderId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(CAST(? AS text), 0))",
                rs -> { }, orderId);
    }

    @Override
    public boolean isCancelled(UUID orderId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM inventory.cancelled_orders WHERE order_id = ?)", Boolean.class, orderId));
    }

    @Override
    public void recordCancellation(UUID orderId) {
        jdbc.update("INSERT INTO inventory.cancelled_orders (order_id) VALUES (?) ON CONFLICT DO NOTHING", orderId);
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
                Instant created,
                Instant updated) {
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
}
