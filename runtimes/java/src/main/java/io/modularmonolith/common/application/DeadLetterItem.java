package io.modularmonolith.common.application;

import java.time.Instant;
import java.util.UUID;

public record DeadLetterItem(
        UUID id,
        UUID eventId,
        String topicName,
        String subscriptionName,
        String errorMessage,
        int attempts,
        Instant failedAtUtc) {
}
