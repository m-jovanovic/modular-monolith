using System.Diagnostics;
using System.Diagnostics.Metrics;

namespace Orbit.Common.EventBus;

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
    public const string ActivitySourceName = "Orbit.Common.EventBus";
    public const string MeterName = "Orbit.Common.EventBus";

    public static readonly ActivitySource ActivitySource = new(ActivitySourceName);
    public static readonly Meter Meter = new(MeterName);

    public static readonly Counter<long> PublishedCounter =
        Meter.CreateCounter<long>("orbit.eventbus.published", description: "Integration events published to topics.");

    public static readonly Counter<long> DeliveredCounter =
        Meter.CreateCounter<long>("orbit.eventbus.delivered", description: "Subscription deliveries completed.");

    public static readonly Counter<long> RetriedCounter =
        Meter.CreateCounter<long>("orbit.eventbus.retried", description: "Subscription delivery retries.");

    public static readonly Counter<long> DeadLetteredCounter =
        Meter.CreateCounter<long>("orbit.eventbus.dead_lettered", description: "Subscription messages moved to dead-letter queue.");
}
