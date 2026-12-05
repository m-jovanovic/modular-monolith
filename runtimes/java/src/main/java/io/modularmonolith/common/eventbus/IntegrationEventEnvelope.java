package io.modularmonolith.common.eventbus;

import io.modularmonolith.common.application.IIntegrationEvent;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;

public record IntegrationEventEnvelope(
        IIntegrationEvent event,
        String topicName,
        String traceParent,
        Instant publishedAtUtc,
        CompletableFuture<Void> acknowledged) {
}
