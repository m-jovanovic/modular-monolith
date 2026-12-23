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
    ShipmentsDb db)
{
    public async Task<Result<Guid>> Handle(
        CreateShipmentForOrderCommand command,
        CancellationToken cancellationToken = default)
    {
        return await db.Session.InTransactionAsync(
            async () =>
            {
                (bool wasCancelled, Guid? existingShipmentId) =
                    await db.LockOrderAndGetStateAsync(command.OrderId, cancellationToken);
                if (wasCancelled)
                {
                    return Result.Success(Guid.Empty);
                }

                if (existingShipmentId is Guid existingId)
                {
                    return Result.Success(existingId);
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

                await db.InsertAsync(shipment, cancellationToken);
                return Result.Success(shipment.Id);
            },
            cancellationToken);
    }
}

internal sealed class OrderStockReservedIntegrationEventHandler(
    CreateShipmentForOrderCommandHandler handler,
    ShipmentsDb db)
    : IntegrationEventHandler<OrderStockReservedIntegrationEvent>, IGroupedIntegrationEventHandler<OrderStockReservedIntegrationEvent>
{
    public Task LockAsync(IReadOnlyCollection<OrderStockReservedIntegrationEvent> integrationEvents, CancellationToken cancellationToken) =>
        db.LockOrdersAsync([.. integrationEvents.Select(e => e.OrderId)], cancellationToken);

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
