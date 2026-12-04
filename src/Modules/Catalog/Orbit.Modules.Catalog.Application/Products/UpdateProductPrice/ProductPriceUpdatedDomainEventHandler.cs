using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Messaging;
using Orbit.Modules.Catalog.Domain.Products;
using Orbit.Modules.Catalog.IntegrationEvents;

namespace Orbit.Modules.Catalog.Application.Products.UpdateProductPrice;

internal sealed class ProductPriceUpdatedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<ProductPriceUpdatedDomainEvent>
{
    public override async Task Handle(
        ProductPriceUpdatedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new ProductPriceUpdatedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ProductId,
                domainEvent.Sku,
                domainEvent.PreviousUnitPrice,
                domainEvent.NewUnitPrice,
                domainEvent.Currency),
            cancellationToken);
    }
}
