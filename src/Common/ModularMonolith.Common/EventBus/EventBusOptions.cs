using System.Diagnostics;
using System.Diagnostics.Metrics;

namespace ModularMonolith.Common.EventBus;

public sealed class EventBusOptions
{
    public const string SectionName = "EventBus";

    /// <summary>
    /// Selects the underlying event bus transport (<c>Channels</c> default, <c>WireBroker</c>, or custom <see cref="IEventBusTransport"/>).
    /// </summary>
    public string Transport { get; set; } = "Channels";

    public int ChannelCapacity { get; set; } = 1024;

    public int MaxDeliveryAttempts { get; set; } = 3;

    public int InitialRetryDelayMs { get; set; } = 75;
}

internal static class EventBusTelemetry
{
    public const string ActivitySourceName = "ModularMonolith.Common.EventBus";
    public const string MeterName = "ModularMonolith.Common.EventBus";

    public static readonly ActivitySource ActivitySource = new(ActivitySourceName);
    public static readonly Meter Meter = new(MeterName);

    public static readonly Counter<long> PublishedCounter =
        Meter.CreateCounter<long>("modular_monolith.eventbus.published", description: "Integration events published to topics.");

    public static readonly Counter<long> DeliveredCounter =
        Meter.CreateCounter<long>("modular_monolith.eventbus.delivered", description: "Subscription deliveries completed.");

    public static readonly Counter<long> RetriedCounter =
        Meter.CreateCounter<long>("modular_monolith.eventbus.retried", description: "Subscription delivery retries.");

    public static readonly Counter<long> DeadLetteredCounter =
        Meter.CreateCounter<long>("modular_monolith.eventbus.dead_lettered", description: "Subscription messages moved to dead-letter queue.");
}
