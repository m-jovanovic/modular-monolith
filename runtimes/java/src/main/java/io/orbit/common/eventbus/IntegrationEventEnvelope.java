package io.orbit.common.eventbus;

import io.orbit.common.application.IIntegrationEvent;
import java.time.Instant;

public record IntegrationEventEnvelope(
        IIntegrationEvent event,
        String topicName,
        String traceParent,
        Instant publishedAtUtc) {
}
