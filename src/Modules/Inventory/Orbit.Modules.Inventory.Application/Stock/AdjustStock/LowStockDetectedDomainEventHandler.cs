using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Messaging;
using Orbit.Modules.Inventory.Domain.Stock;
using Orbit.Modules.Inventory.IntegrationEvents;

namespace Orbit.Modules.Inventory.Application.Stock.AdjustStock;

internal sealed class LowStockDetectedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<LowStockDetectedDomainEvent>
{
    public override async Task Handle(
        LowStockDetectedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new LowStockDetectedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ProductId,
                domainEvent.Sku,
                domainEvent.ProductName,
                domainEvent.AvailableQuantity,
                domainEvent.ReorderThreshold),
            cancellationToken);
    }
}
