using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Messaging;
using Orbit.Modules.Inventory.Domain.Reservations;
using Orbit.Modules.Inventory.IntegrationEvents;

namespace Orbit.Modules.Inventory.Application.Reservations.ReserveOrderStock;

internal sealed class OrderStockReservedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<OrderStockReservedDomainEvent>
{
    public override async Task Handle(
        OrderStockReservedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        ReservedOrderLineContract[] lines = domainEvent.ReservedItems
            .Select(i => new ReservedOrderLineContract(i.ProductId, i.Sku, i.ProductName, i.Quantity))
            .ToArray();

        await eventBus.PublishAsync(
            new OrderStockReservedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.OrderId,
                domainEvent.OrderNumber,
                domainEvent.RecipientName,
                domainEvent.ShippingStreet,
                domainEvent.ShippingCity,
                domainEvent.ShippingCountry,
                domainEvent.ShippingPostalCode,
                lines,
                domainEvent.CustomerId),
            cancellationToken);
    }
}
