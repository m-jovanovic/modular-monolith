package io.modularmonolith.common.eventbus;

public record EventBusOptions(
        int channelCapacity,
        int maxDeliveryAttempts,
        int initialRetryDelayMs) {

    public EventBusOptions {
        channelCapacity = Math.max(16, channelCapacity);
        maxDeliveryAttempts = Math.max(1, maxDeliveryAttempts);
        initialRetryDelayMs = Math.max(1, initialRetryDelayMs);
    }

    public static EventBusOptions defaults() {
        return new EventBusOptions(1024, 3, 75);
    }
}
