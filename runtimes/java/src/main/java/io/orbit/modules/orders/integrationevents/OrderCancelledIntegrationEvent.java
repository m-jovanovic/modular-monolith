package io.orbit.modules.orders.integrationevents;

import io.orbit.common.application.IIntegrationEvent;
import java.time.Instant;
import java.util.UUID;

public record OrderCancelledIntegrationEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID orderId,
        String orderNumber,
        String reason) implements IIntegrationEvent {
}
