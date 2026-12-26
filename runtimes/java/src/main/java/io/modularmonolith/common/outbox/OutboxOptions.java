package io.modularmonolith.common.outbox;

/**
 * {@code Outbox__MaxAttempts}: dispatch attempts before a message is parked with its last error.
 * {@code Outbox__RetryDelaySeconds}: the longest wait between attempts, see {@link #nextAttempt}.
 * {@code Outbox__RetentionDays}: processed outbox and inbox rows older than this are purged hourly; 0 or less
 * keeps them forever.
 * {@code Outbox__Workers}: outbox workers per module in this process, limited by {@link #effectiveWorkers}.
 * {@code dispatchConcurrency}: messages of its batch one worker has in flight. It follows
 * {@code EventBus__ConsumerConcurrency}, the number of them one subscription handles at the same time.
 */
public record OutboxOptions(
        int maxAttempts, int retryDelaySeconds, int retentionDays, int workers, int dispatchConcurrency) {
    public static final int DEFAULT_WORKERS = 4;
    private static final double MIN_RETRY_DELAY_SECONDS = 1;

    /** The attempt count of a message that failed again, and how long it waits for the next attempt. */
    public record NextAttempt(int attempts, double delaySeconds) {
    }

    public OutboxOptions {
        maxAttempts = Math.max(1, maxAttempts);
        retryDelaySeconds = Math.max(0, retryDelaySeconds);
        workers = Math.max(1, workers);
        dispatchConcurrency = Math.max(1, dispatchConcurrency);
    }

    public OutboxOptions(int maxAttempts, int retryDelaySeconds, int retentionDays, int workers) {
        this(maxAttempts, retryDelaySeconds, retentionDays, workers, 1);
    }

    public OutboxOptions(int maxAttempts, int retryDelaySeconds, int retentionDays) {
        this(maxAttempts, retryDelaySeconds, retentionDays, DEFAULT_WORKERS);
    }

    public OutboxOptions(int maxAttempts, int retryDelaySeconds) {
        this(maxAttempts, retryDelaySeconds, 7);
    }

    /**
     * A young message waits a quarter of its age, so it is handled soon after a short outage. The quick
     * retries count only once per {@code retryDelaySeconds} of its age, so it is parked as late as if every wait
     * were a full {@code retryDelaySeconds}.
     */
    public NextAttempt nextAttempt(int attempts, double ageSeconds) {
        double delay = Math.max(MIN_RETRY_DELAY_SECONDS, ageSeconds / 4);
        return delay < retryDelaySeconds
                ? new NextAttempt(Math.max(Math.max(1, attempts), 1 + (int) (ageSeconds / retryDelaySeconds)), delay)
                : new NextAttempt(attempts + 1, retryDelaySeconds);
    }

    public static OutboxOptions defaults() {
        return new OutboxOptions(10, 30, 7);
    }

    public OutboxOptions withWorkers(int effectiveWorkers) {
        return new OutboxOptions(maxAttempts, retryDelaySeconds, retentionDays, effectiveWorkers, dispatchConcurrency);
    }

    /**
     * A worker keeps its connection for a whole batch while the handlers it waits for need connections of
     * their own, so the workers of all modules together may hold at most half of the pool.
     */
    public static int effectiveWorkers(int configuredWorkers, int poolMax, int moduleCount) {
        int allowed = Math.max(1, poolMax / (2 * Math.max(1, moduleCount)));
        return Math.min(Math.max(1, configuredWorkers), allowed);
    }
}
