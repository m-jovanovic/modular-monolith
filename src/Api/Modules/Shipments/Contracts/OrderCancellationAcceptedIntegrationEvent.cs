using ModularMonolith.Common.EventBus;

namespace ModularMonolith.Modules.Shipments.Contracts;

/// <summary>
/// Shipments accepted an order's cancellation: its shipment had not been picked (or did not exist yet), and none
/// will be. Orders completes the cancellation and Inventory releases the reserved stock only on this event.
/// </summary>
public sealed record OrderCancellationAcceptedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid OrderId,
    string OrderNumber) : IntegrationEvent(Id, OccurredOnUtc);
