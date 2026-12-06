package io.modularmonolith.common.application;

public record TopicSubscriptionTelemetry(
        String topicName,
        String eventTypeName,
        String subscriptionName,
        String handlerTypeName,
        int pendingMessages,
        long deliveredCount,
        long retriedCount,
        long deadLetteredCount) {
}
