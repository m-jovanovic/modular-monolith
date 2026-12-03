package io.orbit.modules.catalog.integrationevents;

import io.orbit.common.application.IIntegrationEvent;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record ProductPriceUpdatedIntegrationEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID productId,
        String sku,
        BigDecimal previousUnitPrice,
        BigDecimal newUnitPrice,
        String currency) implements IIntegrationEvent {
}
