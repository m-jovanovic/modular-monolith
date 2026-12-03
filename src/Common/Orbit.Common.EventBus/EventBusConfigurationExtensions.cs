using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.DependencyInjection.Extensions;
using Microsoft.Extensions.Options;
using Orbit.Common.Application.EventBus;

namespace Orbit.Common.EventBus;

public static class EventBusConfigurationExtensions
{
    /// <summary>
    /// Registers Orbit's pluggable EventBus using <c>EventBus:Transport</c> (<c>Channels</c> default or <c>WireBroker</c>),
    /// or respects an <see cref="IEventBusTransport"/> already registered via <see cref="AddOrbitEventBus{TTransport}"/>.
    /// </summary>
    public static IServiceCollection AddOrbitEventBus(
        this IServiceCollection services,
        IConfiguration configuration)
    {
        services.Configure<EventBusOptions>(configuration.GetSection(EventBusOptions.SectionName));

        services.TryAddSingleton<IEventBusTransport>(sp =>
        {
            IOptions<EventBusOptions> opts = sp.GetRequiredService<IOptions<EventBusOptions>>();
            return string.Equals(opts.Value.Transport, "WireBroker", StringComparison.OrdinalIgnoreCase)
                ? new InMemoryWireBrokerTransport(opts)
                : new InMemoryChannelEventBusTransport(opts);
        });

        RegisterCoreEventBusServices(services);
        return services;
    }

    /// <summary>
    /// Registers Orbit's EventBus backed by a custom external message broker transport
    /// (e.g., RabbitMQ, Apache Kafka, Azure Service Bus, AWS SNS/SQS, or NATS JetStream).
    /// </summary>
    public static IServiceCollection AddOrbitEventBus<TTransport>(
        this IServiceCollection services,
        IConfiguration configuration)
        where TTransport : class, IEventBusTransport
    {
        services.Configure<EventBusOptions>(configuration.GetSection(EventBusOptions.SectionName));
        services.Replace(ServiceDescriptor.Singleton<IEventBusTransport, TTransport>());
        RegisterCoreEventBusServices(services);
        return services;
    }

    public static IServiceCollection AddChannelEventBus(
        this IServiceCollection services,
        IConfiguration configuration) =>
        services.AddOrbitEventBus(configuration);

    private static void RegisterCoreEventBusServices(IServiceCollection services)
    {
        services.TryAddSingleton<TopicSubscriptionRegistry>();
        services.TryAddSingleton<ISubscriptionRegistrar>(sp => sp.GetRequiredService<TopicSubscriptionRegistry>());

        services.TryAddSingleton<ChannelEventBus>();
        services.TryAddSingleton<IEventBus>(sp => sp.GetRequiredService<ChannelEventBus>());
        services.TryAddSingleton<IEventBusDiagnostics>(sp => sp.GetRequiredService<ChannelEventBus>());

        services.AddHostedService<ChannelSubscriptionHostedService>();
    }
}
