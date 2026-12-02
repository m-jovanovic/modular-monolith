using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.DependencyInjection.Extensions;
using Orbit.Common.Application.EventBus;

namespace Orbit.Common.EventBus;

public static class EventBusConfigurationExtensions
{
    public static IServiceCollection AddChannelEventBus(
        this IServiceCollection services,
        IConfiguration configuration)
    {
        services.Configure<EventBusOptions>(configuration.GetSection(EventBusOptions.SectionName));

        services.TryAddSingleton<TopicSubscriptionRegistry>();
        services.TryAddSingleton<ISubscriptionRegistrar>(sp => sp.GetRequiredService<TopicSubscriptionRegistry>());

        services.TryAddSingleton<ChannelEventBus>();
        services.TryAddSingleton<IEventBus>(sp => sp.GetRequiredService<ChannelEventBus>());
        services.TryAddSingleton<IEventBusDiagnostics>(sp => sp.GetRequiredService<ChannelEventBus>());

        services.AddHostedService<ChannelSubscriptionHostedService>();

        return services;
    }
}
