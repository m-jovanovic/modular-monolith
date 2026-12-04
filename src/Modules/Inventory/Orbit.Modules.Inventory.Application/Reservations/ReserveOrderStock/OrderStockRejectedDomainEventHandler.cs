using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Messaging;
using Orbit.Modules.Inventory.Domain.Reservations;
using Orbit.Modules.Inventory.IntegrationEvents;

namespace Orbit.Modules.Inventory.Application.Reservations.ReserveOrderStock;

internal sealed class OrderStockRejectedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<OrderStockRejectedDomainEvent>
{
    public override async Task Handle(
        OrderStockRejectedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new OrderStockRejectedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.OrderId,
                domainEvent.OrderNumber,
                domainEvent.Reason),
            cancellationToken);
    }
}
