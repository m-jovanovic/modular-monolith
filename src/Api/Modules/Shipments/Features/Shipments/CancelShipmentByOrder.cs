using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Common.Outbox;
using ModularMonolith.Modules.Orders.Contracts;
using ModularMonolith.Modules.Shipments.Contracts;
using ModularMonolith.Modules.Shipments.Database;
using ModularMonolith.Modules.Shipments.Domain.Shipments;

namespace ModularMonolith.Modules.Shipments.Features.Shipments;

public sealed record CancelShipmentByOrderCommand(Guid OrderId, string OrderNumber);

internal sealed class CancelShipmentByOrderCommandHandler(
    TimeProvider timeProvider,
    ShipmentsDb db)
{
    public async Task<Result> Handle(
        CancelShipmentByOrderCommand command,
        CancellationToken cancellationToken = default)
    {
        return await db.Session.InTransactionAsync(
            async () =>
            {
                await db.LockOrderAsync(command.OrderId, cancellationToken);
                if (await db.WasOrderCancelledAsync(command.OrderId, cancellationToken))
                {
                    return Result.Success();
                }

                // The single decision point between a cancellation and the start of fulfilment: both take this
                // order's lock, and a shipment the warehouse has started on refuses the cancellation. Orders then
                // learns from shipment-fulfilment-started that the order goes ahead.
                Shipment? shipment = await db.GetByOrderForUpdateAsync(command.OrderId, cancellationToken);
                OrderCancellation? accepted = OrderCancellation.Decide(
                    command.OrderId,
                    command.OrderNumber,
                    shipment,
                    timeProvider.GetUtcNow().UtcDateTime);
                if (accepted is null)
                {
                    return Result.Success();
                }

                if (shipment is not null)
                {
                    await db.UpdateAsync(shipment, cancellationToken);
                }

                await db.RecordCancellationAsync(accepted, cancellationToken);
                return Result.Success();
            },
            cancellationToken);
    }
}

internal sealed class OrderCancelledIntegrationEventHandler(
    CancelShipmentByOrderCommandHandler handler)
    : IntegrationEventHandler<OrderCancelledIntegrationEvent>
{
    public override async Task Handle(
        OrderCancelledIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new CancelShipmentByOrderCommand(integrationEvent.OrderId, integrationEvent.OrderNumber),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new AppException(nameof(CancelShipmentByOrderCommand), result.Error);
        }
    }
}

internal sealed class OrderCancellationAcceptedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<OrderCancellationAcceptedDomainEvent>
{
    public override async Task Handle(
        OrderCancellationAcceptedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new OrderCancellationAcceptedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.OrderId,
                domainEvent.OrderNumber),
            cancellationToken);
    }
}
