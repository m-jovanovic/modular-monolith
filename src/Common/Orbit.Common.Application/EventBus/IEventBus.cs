namespace Orbit.Common.Application.EventBus;

public interface IEventBus
{
    Task PublishAsync<TIntegrationEvent>(
        TIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
        where TIntegrationEvent : IIntegrationEvent;
}

public interface ISubscriptionRegistrar
{
    void Subscribe<TIntegrationEvent, THandler>(string subscriptionName)
        where TIntegrationEvent : class, IIntegrationEvent
        where THandler : class, IIntegrationEventHandler<TIntegrationEvent>;
}

public interface IEventBusSubscriptionConfigurator
{
    void Configure(ISubscriptionRegistrar registrar);
}
