using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Messaging;
using Orbit.Modules.Catalog.Domain.Products;
using Orbit.Modules.Catalog.IntegrationEvents;

namespace Orbit.Modules.Catalog.Application.Products.DiscontinueProduct;

internal sealed class ProductDiscontinuedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<ProductDiscontinuedDomainEvent>
{
    public override async Task Handle(
        ProductDiscontinuedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new ProductDiscontinuedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ProductId,
                domainEvent.Sku),
            cancellationToken);
    }
}
