using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Exceptions;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Inventory.IntegrationEvents;
using Orbit.Modules.Shipments.Domain.Shipments;

namespace Orbit.Modules.Shipments.Application.Shipments.CreateShipmentForOrder;

public sealed class OrderStockReservedIntegrationEventHandler(
    ICommandHandler<CreateShipmentForOrderCommand, Guid> handler)
    : IntegrationEventHandler<OrderStockReservedIntegrationEvent>
{
    public override async Task Handle(
        OrderStockReservedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        ShipmentItemInput[] items = integrationEvent.ReservedItems
            .Select(i => new ShipmentItemInput(i.ProductId, i.Sku, i.ProductName, i.Quantity))
            .ToArray();

        Result<Guid> result = await handler.Handle(
            new CreateShipmentForOrderCommand(
                integrationEvent.OrderId,
                integrationEvent.OrderNumber,
                integrationEvent.RecipientName,
                integrationEvent.ShippingStreet,
                integrationEvent.ShippingCity,
                integrationEvent.ShippingCountry,
                integrationEvent.ShippingPostalCode,
                items,
                integrationEvent.CustomerId),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(CreateShipmentForOrderCommand), result.Error);
        }
    }
}
