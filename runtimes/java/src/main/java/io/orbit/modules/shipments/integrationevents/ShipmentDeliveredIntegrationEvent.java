package io.orbit.modules.shipments.integrationevents;

import io.orbit.common.application.IIntegrationEvent;
import java.time.Instant;
import java.util.UUID;

public record ShipmentDeliveredIntegrationEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID shipmentId,
        String shipmentNumber,
        UUID orderId,
        Instant deliveredAtUtc) implements IIntegrationEvent {
}
