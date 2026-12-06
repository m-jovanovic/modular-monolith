package io.modularmonolith.common.eventbus;

/** {@code EventBus__RabbitMq__*}: broker URI, topic exchange name and per-consumer prefetch. */
public record RabbitMqOptions(String connectionString, String exchange, int prefetchCount) {
    public RabbitMqOptions {
        connectionString = connectionString == null || connectionString.isBlank()
                ? "amqp://guest:guest@localhost:5672/"
                : connectionString.trim();
        exchange = exchange == null || exchange.isBlank() ? "integration-events" : exchange.trim();
        prefetchCount = Math.max(1, prefetchCount);
    }

    public static RabbitMqOptions defaults() {
        return new RabbitMqOptions(null, null, 1);
    }
}
