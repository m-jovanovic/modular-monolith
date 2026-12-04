using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Messaging;
using Orbit.Modules.Shipments.Domain.Shipments;
using Orbit.Modules.Shipments.IntegrationEvents;

namespace Orbit.Modules.Shipments.Application.Shipments.ConfirmShipmentDelivery;

internal sealed class ShipmentDeliveredDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<ShipmentDeliveredDomainEvent>
{
    public override async Task Handle(
        ShipmentDeliveredDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new ShipmentDeliveredIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ShipmentId,
                domainEvent.ShipmentNumber,
                domainEvent.OrderId,
                domainEvent.DeliveredAtUtc),
            cancellationToken);
    }
}
