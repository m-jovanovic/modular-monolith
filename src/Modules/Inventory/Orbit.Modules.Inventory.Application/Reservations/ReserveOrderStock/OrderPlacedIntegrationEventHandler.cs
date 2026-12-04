using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Exceptions;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Orders.IntegrationEvents;

namespace Orbit.Modules.Inventory.Application.Reservations.ReserveOrderStock;

public sealed class OrderPlacedIntegrationEventHandler(
    ICommandHandler<ReserveOrderStockCommand> handler)
    : IntegrationEventHandler<OrderPlacedIntegrationEvent>
{
    public override async Task Handle(
        OrderPlacedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        ReserveOrderStockLine[] lines = integrationEvent.Items
            .Select(i => new ReserveOrderStockLine(i.ProductId, i.Sku, i.ProductName, i.Quantity))
            .ToArray();

        Result result = await handler.Handle(
            new ReserveOrderStockCommand(
                integrationEvent.OrderId,
                integrationEvent.OrderNumber,
                integrationEvent.RecipientName ?? integrationEvent.CustomerName,
                integrationEvent.ShippingStreet,
                integrationEvent.ShippingCity,
                integrationEvent.ShippingCountry,
                integrationEvent.ShippingPostalCode,
                lines,
                integrationEvent.CustomerId),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(ReserveOrderStockCommand), result.Error);
        }
    }
}
