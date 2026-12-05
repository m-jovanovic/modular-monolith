package io.orbit.modules.catalog.contracts;

import io.orbit.common.application.IIntegrationEvent;
import java.time.Instant;
import java.util.UUID;

public record ProductDiscontinuedIntegrationEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID productId,
        String sku) implements IIntegrationEvent {
}
