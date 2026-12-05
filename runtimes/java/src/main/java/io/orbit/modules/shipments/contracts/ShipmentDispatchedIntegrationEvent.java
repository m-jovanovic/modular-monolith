package io.orbit.modules.shipments.contracts;

import io.orbit.common.application.IIntegrationEvent;
import java.time.Instant;
import java.util.UUID;

public record ShipmentDispatchedIntegrationEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID shipmentId,
        String shipmentNumber,
        UUID orderId,
        String carrier,
        String trackingCode) implements IIntegrationEvent {
}
