package io.modularmonolith.common.outbox;

/**
 * {@code Outbox__MaxAttempts}: dispatch attempts before a message is parked with its last error.
 * {@code Outbox__RetryDelaySeconds}: wait between attempts.
 */
public record OutboxOptions(int maxAttempts, int retryDelaySeconds) {
    public OutboxOptions {
        maxAttempts = Math.max(1, maxAttempts);
        retryDelaySeconds = Math.max(0, retryDelaySeconds);
    }

    public static OutboxOptions defaults() {
        return new OutboxOptions(10, 30);
    }
}
