using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Messaging;
using Orbit.Modules.Orders.Domain.Orders;
using Orbit.Modules.Orders.IntegrationEvents;

namespace Orbit.Modules.Orders.Application.Orders.PlaceOrder;

internal sealed class OrderPlacedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<OrderPlacedDomainEvent>
{
    public override async Task Handle(
        OrderPlacedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        OrderLineItemContract[] items = domainEvent.Items
            .Select(i => new OrderLineItemContract(i.ProductId, i.Sku, i.ProductName, i.Quantity, i.UnitPrice))
            .ToArray();

        await eventBus.PublishAsync(
            new OrderPlacedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.OrderId,
                domainEvent.OrderNumber,
                domainEvent.CustomerId,
                domainEvent.CustomerName,
                domainEvent.CustomerEmail,
                domainEvent.ShippingStreet,
                domainEvent.ShippingCity,
                domainEvent.ShippingCountry,
                domainEvent.ShippingPostalCode,
                items,
                domainEvent.RecipientName),
            cancellationToken);
    }
}
