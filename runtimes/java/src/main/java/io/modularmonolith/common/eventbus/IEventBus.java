package io.modularmonolith.common.eventbus;

/**
 * Publishes integration events to topic subscribers. Two transports implement it:
 * {@link InMemoryEventBus} (bounded queues, the default) and {@link RabbitMqEventBus}.
 * Pick one with {@code EventBus__Transport} ({@code InMemory} or {@code RabbitMq}).
 */
public interface IEventBus extends AutoCloseable {
    /** Short transport name reported by diagnostics and telemetry. */
    String transportName();

    /**
     * Returns once every subscriber has the event: handled (in-memory) or confirmed by the broker
     * (RabbitMQ). Throws when it could not be delivered, so the outbox row stays pending.
     */
    void publish(IIntegrationEvent integrationEvent);

    /** Freezes the subscriptions and starts consuming. */
    void start();

    /** Messages waiting for one subscription that its handler has not picked up yet. */
    int pendingCount(String subscriptionName);

    /** Messages in the subscription's broker dead-letter queue. */
    int deadLetterCount(String subscriptionName);

    /**
     * Moves the messages in the subscription's broker dead-letter queue back to its queue and returns how many
     * it moved. Throws {@link IllegalStateException} when the broker is unreachable or fails midway.
     */
    int redrive(String subscriptionName);

    @Override
    void close();
}
