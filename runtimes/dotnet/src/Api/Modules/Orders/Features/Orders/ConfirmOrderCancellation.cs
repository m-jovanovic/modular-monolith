using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Orders.Database;
using ModularMonolith.Modules.Shipments.Contracts;

namespace ModularMonolith.Modules.Orders.Features.Orders;

public sealed record ConfirmOrderCancellationCommand(Guid OrderId);

internal sealed class ConfirmOrderCancellationCommandHandler(
    TimeProvider timeProvider,
    OrdersDb db)
{
    public Task<Result> Handle(ConfirmOrderCancellationCommand command, CancellationToken cancellationToken = default) =>
        db.ApplySagaChangeAsync(command.OrderId, order => order.ConfirmCancellation(timeProvider.GetUtcNow().UtcDateTime), cancellationToken);
}

internal sealed class OrderCancellationAcceptedIntegrationEventHandler(
    ConfirmOrderCancellationCommandHandler handler)
    : IntegrationEventHandler<OrderCancellationAcceptedIntegrationEvent>
{
    public override async Task Handle(
        OrderCancellationAcceptedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new ConfirmOrderCancellationCommand(integrationEvent.OrderId),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new AppException(nameof(ConfirmOrderCancellationCommand), result.Error);
        }
    }
}
