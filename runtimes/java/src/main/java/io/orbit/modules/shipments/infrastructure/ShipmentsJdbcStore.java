package io.orbit.modules.shipments.infrastructure;

import io.orbit.common.infrastructure.ModuleOutboxSupport;
import io.orbit.modules.shipments.application.ShipmentsContracts.IShipmentsReadQueries;
import io.orbit.modules.shipments.application.ShipmentsContracts.ShipmentItemResponse;
import io.orbit.modules.shipments.application.ShipmentsContracts.ShipmentResponse;
import io.orbit.modules.shipments.domain.Shipment;
import io.orbit.modules.shipments.domain.ShipmentsDomainTypes.IShipmentRepository;
import io.orbit.modules.shipments.domain.ShipmentsDomainTypes.ShipmentStatus;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

final class ShipmentsJdbcStore implements IShipmentRepository, IShipmentsReadQueries {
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

    private final JdbcTemplate jdbc;
    private final ModuleOutboxSupport outbox;

    ShipmentsJdbcStore(JdbcTemplate jdbc, ModuleOutboxSupport outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    @Override
    public Optional<Shipment> getById(UUID id) {
        List<HeadRow> heads = jdbc.query(
                "SELECT id, shipment_number, order_id, order_number, recipient_name, shipping_street, shipping_city, shipping_country, shipping_postal_code, status, carrier, tracking_code, created_at_utc, updated_at_utc, dispatched_at_utc, delivered_at_utc "
                        + "FROM shipments.shipments WHERE id = ?",
                (rs, n) -> mapHead(rs),
                id);
        return loadDomainShipment(heads);
    }

    @Override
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

    @Override
    public void insert(Shipment s) {
        jdbc.update(
                "INSERT INTO shipments.shipments (id, shipment_number, order_id, order_number, recipient_name, shipping_street, shipping_city, shipping_country, shipping_postal_code, status, carrier, tracking_code, created_at_utc, updated_at_utc, dispatched_at_utc, delivered_at_utc) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                s.id(), s.shipmentNumber(), s.orderId(), s.orderNumber(), s.recipientName(),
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

    @Override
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

    @Override
    public List<ShipmentResponse> findShipments(String status) {
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(
                "SELECT id, shipment_number, order_id, order_number, recipient_name, shipping_street, shipping_city, shipping_country, shipping_postal_code, status, carrier, tracking_code, created_at_utc, updated_at_utc, dispatched_at_utc, delivered_at_utc "
                        + "FROM shipments.shipments");
        if (status != null) {
            sql.append(" WHERE status = ?");
            params.add(status);
        }
        sql.append(" ORDER BY created_at_utc DESC LIMIT 100");

        List<HeadRow> heads = jdbc.query(sql.toString(), (rs, n) -> mapHead(rs), params.toArray());
        if (heads.isEmpty()) {
            return List.of();
        }
        UUID[] shipmentIds = heads.stream().map(HeadRow::id).toArray(UUID[]::new);
        Map<UUID, List<ShipmentItemResponse>> itemsMap = fetchItemsByShipmentIds(shipmentIds);
        return heads.stream()
                .map(h -> toResponse(h, itemsMap.getOrDefault(h.id(), List.of())))
                .toList();
    }

    @Override
    public Optional<ShipmentResponse> findShipmentById(UUID shipmentId) {
        List<HeadRow> heads = jdbc.query(
                "SELECT id, shipment_number, order_id, order_number, recipient_name, shipping_street, shipping_city, shipping_country, shipping_postal_code, status, carrier, tracking_code, created_at_utc, updated_at_utc, dispatched_at_utc, delivered_at_utc "
                        + "FROM shipments.shipments WHERE id = ?",
                (rs, n) -> mapHead(rs),
                shipmentId);
        if (heads.isEmpty()) {
            return Optional.empty();
        }
        List<ShipmentItemResponse> items = jdbc.query(
                "SELECT id, product_id, sku, product_name, quantity "
                        + "FROM shipments.shipment_items WHERE shipment_id = ? ORDER BY sku ASC",
                (rs, n) -> new ShipmentItemResponse(
                        rs.getObject("id", UUID.class),
                        rs.getObject("product_id", UUID.class),
                        rs.getString("sku"),
                        rs.getString("product_name"),
                        rs.getInt("quantity")),
                shipmentId);
        return Optional.of(toResponse(heads.get(0), items));
    }

    private Map<UUID, List<ShipmentItemResponse>> fetchItemsByShipmentIds(UUID[] shipmentIds) {
        return jdbc.execute((Connection conn) -> {
            Array arr = conn.createArrayOf("uuid", shipmentIds);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT shipment_id, id, product_id, sku, product_name, quantity "
                            + "FROM shipments.shipment_items WHERE shipment_id = ANY(?) ORDER BY sku ASC")) {
                ps.setArray(1, arr);
                try (ResultSet rs = ps.executeQuery()) {
                    Map<UUID, List<ShipmentItemResponse>> map = new LinkedHashMap<>();
                    while (rs.next()) {
                        UUID sid = rs.getObject("shipment_id", UUID.class);
                        map.computeIfAbsent(sid, k -> new ArrayList<>()).add(new ShipmentItemResponse(
                                rs.getObject("id", UUID.class),
                                rs.getObject("product_id", UUID.class),
                                rs.getString("sku"),
                                rs.getString("product_name"),
                                rs.getInt("quantity")));
                    }
                    return map;
                }
            } finally {
                arr.free();
            }
        });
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

    private static ShipmentResponse toResponse(HeadRow h, List<ShipmentItemResponse> items) {
        return new ShipmentResponse(
                h.id(), h.shipmentNumber(), h.orderId(), h.orderNumber(), h.recipientName(),
                h.street(), h.city(), h.country(), h.postal(), h.status(), h.carrier(), h.trackingCode(),
                h.createdAtUtc(), h.dispatchedAtUtc(), h.deliveredAtUtc(), items);
    }
}
