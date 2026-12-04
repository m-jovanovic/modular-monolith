using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Messaging;
using Orbit.Modules.Shipments.Domain.Shipments;
using Orbit.Modules.Shipments.IntegrationEvents;

namespace Orbit.Modules.Shipments.Application.Shipments.DispatchShipment;

internal sealed class ShipmentDispatchedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<ShipmentDispatchedDomainEvent>
{
    public override async Task Handle(
        ShipmentDispatchedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new ShipmentDispatchedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ShipmentId,
                domainEvent.ShipmentNumber,
                domainEvent.OrderId,
                domainEvent.Carrier,
                domainEvent.TrackingCode),
            cancellationToken);
    }
}
