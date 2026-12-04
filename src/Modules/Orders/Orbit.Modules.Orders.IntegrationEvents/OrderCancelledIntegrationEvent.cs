using Orbit.Common.Application.EventBus;

namespace Orbit.Modules.Orders.IntegrationEvents;

public sealed record OrderCancelledIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid OrderId,
    string OrderNumber,
    string Reason) : IntegrationEvent(Id, OccurredOnUtc);
