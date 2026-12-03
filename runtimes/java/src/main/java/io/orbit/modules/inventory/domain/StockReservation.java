package io.orbit.modules.inventory.domain;

import io.orbit.common.domain.Entity;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.OrderStockRejectedDomainEvent;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.OrderStockReservedDomainEvent;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.ReservationStatus;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.ReservedLineSnapshot;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

public final class StockReservation extends Entity {
    public record ReservationLine(
            UUID id,
            UUID stockReservationId,
            UUID productId,
            String sku,
            String productName,
            int quantity) {
    }

    private UUID id;
    private UUID orderId;
    private String orderNumber;
    private String recipientName;
    private String shippingStreet;
    private String shippingCity;
    private String shippingCountry;
    private String shippingPostalCode;
    private ReservationStatus status;
    private String rejectionReason;
    private Instant createdAtUtc;
    private Instant updatedAtUtc;
    private final List<ReservationLine> lines = new ArrayList<>();

    private StockReservation() {
    }

    public static StockReservation createReserved(
            UUID orderId,
            String orderNumber,
            String recipientName,
            String shippingStreet,
            String shippingCity,
            String shippingCountry,
            String shippingPostalCode,
            List<ReservedLineSnapshot> items,
            Instant utcNow) {
        UUID rid = UUID.randomUUID();
        StockReservation r = new StockReservation();
        r.id = rid;
        r.orderId = orderId;
        r.orderNumber = orderNumber;
        r.recipientName = recipientName;
        r.shippingStreet = shippingStreet;
        r.shippingCity = shippingCity;
        r.shippingCountry = shippingCountry;
        r.shippingPostalCode = shippingPostalCode;
        r.status = ReservationStatus.Reserved;
        r.createdAtUtc = utcNow;
        r.updatedAtUtc = utcNow;
        for (ReservedLineSnapshot item : items) {
            r.lines.add(new ReservationLine(
                    UUID.randomUUID(), rid, item.productId(), item.sku(), item.productName(), item.quantity()));
        }
        r.raise(new OrderStockReservedDomainEvent(
                orderId, orderNumber, recipientName,
                shippingStreet, shippingCity, shippingCountry, shippingPostalCode,
                items, utcNow));
        return r;
    }

    public static StockReservation createRejected(
            UUID orderId,
            String orderNumber,
            String recipientName,
            String reason,
            Instant utcNow) {
        StockReservation r = new StockReservation();
        r.id = UUID.randomUUID();
        r.orderId = orderId;
        r.orderNumber = orderNumber;
        r.recipientName = recipientName != null ? recipientName : "";
        r.shippingStreet = "";
        r.shippingCity = "";
        r.shippingCountry = "";
        r.shippingPostalCode = "";
        r.status = ReservationStatus.Rejected;
        r.rejectionReason = reason;
        r.createdAtUtc = utcNow;
        r.updatedAtUtc = utcNow;
        r.raise(new OrderStockRejectedDomainEvent(orderId, orderNumber, reason, utcNow));
        return r;
    }

    public static StockReservation rehydrate(
            UUID id,
            UUID orderId,
            String orderNumber,
            String recipientName,
            String shippingStreet,
            String shippingCity,
            String shippingCountry,
            String shippingPostalCode,
            ReservationStatus status,
            String rejectionReason,
            Instant createdAtUtc,
            Instant updatedAtUtc,
            List<ReservationLine> existingLines) {
        StockReservation r = new StockReservation();
        r.id = id;
        r.orderId = orderId;
        r.orderNumber = orderNumber;
        r.recipientName = recipientName;
        r.shippingStreet = shippingStreet;
        r.shippingCity = shippingCity;
        r.shippingCountry = shippingCountry;
        r.shippingPostalCode = shippingPostalCode;
        r.status = status;
        r.rejectionReason = rejectionReason;
        r.createdAtUtc = createdAtUtc;
        r.updatedAtUtc = updatedAtUtc;
        r.lines.addAll(existingLines);
        return r;
    }

    public boolean markReleased(Instant utcNow) {
        if (status != ReservationStatus.Reserved) {
            return false;
        }
        status = ReservationStatus.Released;
        updatedAtUtc = utcNow;
        return true;
    }

    public boolean markCommitted(Instant utcNow) {
        if (status != ReservationStatus.Reserved) {
            return false;
        }
        status = ReservationStatus.Committed;
        updatedAtUtc = utcNow;
        return true;
    }

    public UUID id() {
        return id;
    }

    public UUID orderId() {
        return orderId;
    }

    public String orderNumber() {
        return orderNumber;
    }

    public String recipientName() {
        return recipientName;
    }

    public String shippingStreet() {
        return shippingStreet;
    }

    public String shippingCity() {
        return shippingCity;
    }

    public String shippingCountry() {
        return shippingCountry;
    }

    public String shippingPostalCode() {
        return shippingPostalCode;
    }

    public ReservationStatus status() {
        return status;
    }

    public String rejectionReason() {
        return rejectionReason;
    }

    public Instant createdAtUtc() {
        return createdAtUtc;
    }

    public Instant updatedAtUtc() {
        return updatedAtUtc;
    }

    public List<ReservationLine> lines() {
        return Collections.unmodifiableList(lines);
    }
}
