package io.modularmonolith.common.outbox;

import java.time.Instant;
import java.util.UUID;

/**
 * An unprocessed outbox message whose last dispatch failed. {@code isParked} means every attempt is used up:
 * the message stays until someone retries it.
 */
public record FailedOutboxMessage(
        UUID id,
        String module,
        String type,
        Instant occurredOnUtc,
        int attempts,
        boolean isParked,
        Instant nextAttemptOnUtc,
        String error) {
}
