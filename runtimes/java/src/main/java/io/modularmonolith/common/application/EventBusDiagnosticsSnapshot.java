package io.modularmonolith.common.application;

import java.util.List;

public record EventBusDiagnosticsSnapshot(
        long totalPublished,
        long totalDelivered,
        long totalRetried,
        long totalDeadLettered,
        int activeInFlight,
        List<TopicSubscriptionTelemetry> subscriptions,
        List<DeadLetterItem> deadLetters) {
}
