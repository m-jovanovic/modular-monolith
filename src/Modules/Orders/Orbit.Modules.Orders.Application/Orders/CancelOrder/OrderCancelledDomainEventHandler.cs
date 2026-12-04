using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Messaging;
using Orbit.Modules.Orders.Domain.Orders;
using Orbit.Modules.Orders.IntegrationEvents;

namespace Orbit.Modules.Orders.Application.Orders.CancelOrder;

internal sealed class OrderCancelledDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<OrderCancelledDomainEvent>
{
    public override async Task Handle(
        OrderCancelledDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new OrderCancelledIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.OrderId,
                domainEvent.OrderNumber,
                domainEvent.Reason),
            cancellationToken);
    }
}
