package io.modularmonolith.common.outbox;

/**
 * {@code Outbox__MaxAttempts}: dispatch attempts before a message is parked with its last error.
 * {@code Outbox__RetryDelaySeconds}: wait between attempts.
 * {@code Outbox__RetentionDays}: processed outbox and inbox rows older than this are purged hourly; 0 or less
 * keeps them forever.
 */
public record OutboxOptions(int maxAttempts, int retryDelaySeconds, int retentionDays) {
    public OutboxOptions {
        maxAttempts = Math.max(1, maxAttempts);
        retryDelaySeconds = Math.max(0, retryDelaySeconds);
    }

    public OutboxOptions(int maxAttempts, int retryDelaySeconds) {
        this(maxAttempts, retryDelaySeconds, 7);
    }

    public static OutboxOptions defaults() {
        return new OutboxOptions(10, 30, 7);
    }
}
