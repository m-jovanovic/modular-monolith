using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Inventory.Contracts;
using ModularMonolith.Modules.Orders.Database;

namespace ModularMonolith.Modules.Orders.Features.Orders;

public sealed record ConfirmOrderStockCommand(Guid OrderId);

internal sealed class ConfirmOrderStockCommandHandler(
    TimeProvider timeProvider,
    OrdersDb db)
{
    public Task<Result> Handle(ConfirmOrderStockCommand command, CancellationToken cancellationToken = default) =>
        db.ApplySagaChangeAsync(command.OrderId, order => order.ConfirmStock(timeProvider.GetUtcNow().UtcDateTime), cancellationToken);
}

internal sealed class OrderStockReservedIntegrationEventHandler(
    ConfirmOrderStockCommandHandler handler,
    OrdersDb db)
    : IntegrationEventHandler<OrderStockReservedIntegrationEvent>, IGroupedIntegrationEventHandler<OrderStockReservedIntegrationEvent>
{
    public Task LockAsync(IReadOnlyCollection<OrderStockReservedIntegrationEvent> integrationEvents, CancellationToken cancellationToken) =>
        db.LockOrdersAsync([.. integrationEvents.Select(e => e.OrderId)], cancellationToken);

    public override async Task Handle(
        OrderStockReservedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new ConfirmOrderStockCommand(integrationEvent.OrderId),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new AppException(nameof(ConfirmOrderStockCommand), result.Error);
        }
    }
}
