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
    public Task Handle(
        CancelShipmentByOrderCommand command,
        CancellationToken cancellationToken = default)
    {
        return db.Session.InTransactionAsync(
            async () =>
            {
                await db.LockOrderAsync(command.OrderId, cancellationToken);
                if (await db.WasOrderCancelledAsync(command.OrderId, cancellationToken))
                {
                    return;
                }

                // The order lock serializes cancellation with creation. The shipment row lock
                // serializes it with warehouse transitions once a shipment exists.
                Shipment? shipment = await db.GetByOrderForUpdateAsync(command.OrderId, cancellationToken);
                OrderCancellation? accepted = OrderCancellation.Decide(
                    command.OrderId,
                    command.OrderNumber,
                    shipment,
                    timeProvider.GetUtcNow().UtcDateTime);
                if (accepted is null)
                {
                    return;
                }

                if (shipment is not null)
                {
                    await db.UpdateAsync(shipment, cancellationToken);
                }

                await db.RecordCancellationAsync(accepted, cancellationToken);
            },
            cancellationToken);
    }
}

internal sealed class OrderCancelledIntegrationEventHandler(
    CancelShipmentByOrderCommandHandler handler)
    : IntegrationEventHandler<OrderCancelledIntegrationEvent>
{
    public override Task Handle(
        OrderCancelledIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default) =>
        handler.Handle(
            new CancelShipmentByOrderCommand(integrationEvent.OrderId, integrationEvent.OrderNumber),
            cancellationToken);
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
