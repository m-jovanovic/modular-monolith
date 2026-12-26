using ModularMonolith.Common.Domain;

namespace ModularMonolith.Common.EventBus;

/// <summary>
/// Publishes integration events to topic subscribers. Two transports implement it:
/// <see cref="InMemoryEventBus"/> (bounded channels, the default) and <see cref="RabbitMqEventBus"/>.
/// Pick one with <c>EventBus:Transport</c> (<c>InMemory</c> or <c>RabbitMq</c>).
/// </summary>
public interface IEventBus
{
    /// <summary>Short transport name reported by diagnostics and telemetry.</summary>
    string TransportName { get; }

    Task PublishAsync<TIntegrationEvent>(
        TIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
        where TIntegrationEvent : IIntegrationEvent;

    /// <summary>Messages waiting for one subscription. RabbitMQ also counts the deliveries it has not acked yet.</summary>
    ValueTask<int> GetPendingCountAsync(string subscriptionName, CancellationToken cancellationToken = default);

    /// <summary>Messages in one subscription's broker dead-letter queue, or 0 while the broker is unreachable.</summary>
    ValueTask<int> GetDeadLetterCountAsync(string subscriptionName, CancellationToken cancellationToken = default);

    /// <summary>
    /// Moves the messages in one subscription's broker dead-letter queue back to its queue and returns how many it
    /// moved. The in-memory transport has no such queue.
    /// </summary>
    Task<Result<int>> RedriveAsync(string subscriptionName, CancellationToken cancellationToken = default);
}
