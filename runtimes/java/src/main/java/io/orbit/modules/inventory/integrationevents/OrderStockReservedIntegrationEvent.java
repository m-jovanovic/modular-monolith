package io.orbit.modules.inventory.integrationevents;

import io.orbit.common.application.IIntegrationEvent;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record OrderStockReservedIntegrationEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID orderId,
        String orderNumber,
        String recipientName,
        String shippingStreet,
        String shippingCity,
        String shippingCountry,
        String shippingPostalCode,
        List<ReservedOrderLineContract> reservedItems) implements IIntegrationEvent {
}
