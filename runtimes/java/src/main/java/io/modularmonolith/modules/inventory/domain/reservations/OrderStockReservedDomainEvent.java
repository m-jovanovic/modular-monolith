package io.modularmonolith.modules.inventory.domain.reservations;

import io.modularmonolith.common.domain.IDomainEvent;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record OrderStockReservedDomainEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID orderId,
        UUID customerId,
        String orderNumber,
        String recipientName,
        String shippingStreet,
        String shippingCity,
        String shippingCountry,
        String shippingPostalCode,
        List<ReservedLineSnapshot> reservedItems) implements IDomainEvent {

    public OrderStockReservedDomainEvent(
            UUID orderId,
            UUID customerId,
            String orderNumber,
            String recipientName,
            String shippingStreet,
            String shippingCity,
            String shippingCountry,
            String shippingPostalCode,
            List<ReservedLineSnapshot> reservedItems,
            Instant occurredOnUtc) {
        this(UUID.randomUUID(), occurredOnUtc, orderId, customerId, orderNumber, recipientName,
                shippingStreet, shippingCity, shippingCountry, shippingPostalCode, List.copyOf(reservedItems));
    }
}
