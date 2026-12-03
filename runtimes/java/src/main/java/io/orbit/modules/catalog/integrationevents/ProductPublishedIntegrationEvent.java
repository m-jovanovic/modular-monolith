package io.orbit.modules.catalog.integrationevents;

import io.orbit.common.application.IIntegrationEvent;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record ProductPublishedIntegrationEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID productId,
        String sku,
        String name,
        BigDecimal unitPrice,
        String currency,
        int initialStockQuantity,
        int reorderThreshold) implements IIntegrationEvent {
}
