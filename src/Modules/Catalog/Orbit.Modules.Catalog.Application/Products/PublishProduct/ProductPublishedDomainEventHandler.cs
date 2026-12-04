using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Messaging;
using Orbit.Modules.Catalog.Domain.Products;
using Orbit.Modules.Catalog.IntegrationEvents;

namespace Orbit.Modules.Catalog.Application.Products.PublishProduct;

internal sealed class ProductPublishedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<ProductPublishedDomainEvent>
{
    public override async Task Handle(
        ProductPublishedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new ProductPublishedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ProductId,
                domainEvent.Sku,
                domainEvent.Name,
                domainEvent.UnitPrice,
                domainEvent.Currency,
                domainEvent.InitialStockQuantity,
                domainEvent.ReorderThreshold),
            cancellationToken);
    }
}
