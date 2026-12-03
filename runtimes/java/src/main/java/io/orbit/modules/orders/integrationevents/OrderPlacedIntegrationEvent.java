package io.orbit.modules.orders.integrationevents;

import io.orbit.common.application.IIntegrationEvent;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record OrderPlacedIntegrationEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID orderId,
        String orderNumber,
        UUID customerId,
        String customerName,
        String customerEmail,
        String shippingStreet,
        String shippingCity,
        String shippingCountry,
        String shippingPostalCode,
        List<OrderLineItemContract> items) implements IIntegrationEvent {

    public record OrderLineItemContract(
            UUID productId,
            String sku,
            String productName,
            int quantity,
            BigDecimal unitPrice) {
    }
}
