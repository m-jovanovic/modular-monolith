package io.modularmonolith.common.eventbus;

import io.modularmonolith.common.application.IIntegrationEvent;
import io.modularmonolith.common.application.IIntegrationEventHandler;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

public final class SubscriptionChannel {
    private final Class<? extends IIntegrationEvent> eventType;
    private final String topicName;
    private final String subscriptionName;
    private final String handlerTypeName;
    private final IIntegrationEventHandler<?> handler;
    private final LinkedBlockingQueue<IntegrationEventEnvelope> queue;
    private final AtomicLong deliveredCount = new AtomicLong();
    private final AtomicLong retriedCount = new AtomicLong();
    private final AtomicLong deadLetteredCount = new AtomicLong();

    public SubscriptionChannel(
            Class<? extends IIntegrationEvent> eventType,
            String topicName,
            String subscriptionName,
            String handlerTypeName,
            IIntegrationEventHandler<?> handler,
            int capacity) {
        this.eventType = eventType;
        this.topicName = topicName;
        this.subscriptionName = subscriptionName;
        this.handlerTypeName = handlerTypeName;
        this.handler = handler;
        this.queue = new LinkedBlockingQueue<>(Math.max(16, capacity));
    }

    public Class<? extends IIntegrationEvent> eventType() {
        return eventType;
    }

    public String topicName() {
        return topicName;
    }

    public String subscriptionName() {
        return subscriptionName;
    }

    public String handlerTypeName() {
        return handlerTypeName;
    }

    public IIntegrationEventHandler<?> handler() {
        return handler;
    }

    public LinkedBlockingQueue<IntegrationEventEnvelope> queue() {
        return queue;
    }

    public int pendingCount() {
        return queue.size();
    }

    public long deliveredCount() {
        return deliveredCount.get();
    }

    public long retriedCount() {
        return retriedCount.get();
    }

    public long deadLetteredCount() {
        return deadLetteredCount.get();
    }

    public void recordDelivered() {
        deliveredCount.incrementAndGet();
    }

    public void recordRetry() {
        retriedCount.incrementAndGet();
    }

    public void recordDeadLetter() {
        deadLetteredCount.incrementAndGet();
    }
}
