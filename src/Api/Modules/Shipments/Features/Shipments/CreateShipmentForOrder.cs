using Microsoft.EntityFrameworkCore;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Inventory.Contracts;
using ModularMonolith.Modules.Shipments.Database;
using ModularMonolith.Modules.Shipments.Domain.Shipments;

namespace ModularMonolith.Modules.Shipments.Features.Shipments;

public sealed record CreateShipmentForOrderCommand(
    Guid OrderId,
    string OrderNumber,
    string RecipientName,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    IReadOnlyCollection<ShipmentItemInput> Items,
    Guid? CustomerId = null);

internal sealed class CreateShipmentForOrderCommandHandler(
    TimeProvider timeProvider,
    ShipmentsDbContext dbContext)
{
    public async Task<Result<Guid>> Handle(
        CreateShipmentForOrderCommand command,
        CancellationToken cancellationToken = default)
    {
        await dbContext.LockOrderAsync(command.OrderId, cancellationToken);
        if (await dbContext.WasOrderCancelledAsync(command.OrderId, cancellationToken))
        {
            return Guid.Empty;
        }

        Shipment? existing = await dbContext.Shipments.Include(s => s.Items).SingleOrDefaultAsync(s => s.OrderId == command.OrderId, cancellationToken);
        if (existing is not null)
        {
            return existing.Id;
        }

        Shipment shipment = Shipment.Create(
            command.OrderId,
            command.OrderNumber,
            command.RecipientName,
            command.ShippingStreet,
            command.ShippingCity,
            command.ShippingCountry,
            command.ShippingPostalCode,
            command.Items,
            timeProvider.GetUtcNow().UtcDateTime,
            command.CustomerId);

        dbContext.Shipments.Add(shipment);
        await dbContext.SaveChangesAsync(cancellationToken);

        return shipment.Id;
    }
}

internal sealed class OrderStockReservedIntegrationEventHandler(
    CreateShipmentForOrderCommandHandler handler)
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
            throw new AppException(nameof(CreateShipmentForOrderCommand), result.Error);
        }
    }
}
