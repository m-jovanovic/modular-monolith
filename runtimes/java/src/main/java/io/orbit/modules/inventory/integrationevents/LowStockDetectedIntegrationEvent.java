package io.orbit.modules.inventory.integrationevents;

import io.orbit.common.application.IIntegrationEvent;
import java.time.Instant;
import java.util.UUID;

public record LowStockDetectedIntegrationEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID productId,
        String sku,
        String productName,
        int availableQuantity,
        int reorderThreshold) implements IIntegrationEvent {
}
