package io.modularmonolith.modules.shipments.contracts;

import io.modularmonolith.common.application.IIntegrationEvent;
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
