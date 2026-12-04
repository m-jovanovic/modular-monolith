package io.orbit.modules.inventory.domain.reservations;

import io.orbit.common.domain.IDomainEvent;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record OrderStockReservedDomainEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID orderId,
        String orderNumber,
        String recipientName,
        String shippingStreet,
        String shippingCity,
        String shippingCountry,
        String shippingPostalCode,
        List<ReservedLineSnapshot> reservedItems) implements IDomainEvent {

    public OrderStockReservedDomainEvent(
            UUID orderId,
            String orderNumber,
            String recipientName,
            String shippingStreet,
            String shippingCity,
            String shippingCountry,
            String shippingPostalCode,
            List<ReservedLineSnapshot> reservedItems,
            Instant occurredOnUtc) {
        this(UUID.randomUUID(), occurredOnUtc, orderId, orderNumber, recipientName,
                shippingStreet, shippingCity, shippingCountry, shippingPostalCode, List.copyOf(reservedItems));
    }
}
