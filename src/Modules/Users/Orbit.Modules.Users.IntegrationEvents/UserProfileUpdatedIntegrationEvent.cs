using Orbit.Common.Application.EventBus;

namespace Orbit.Modules.Users.IntegrationEvents;

public sealed record UserProfileUpdatedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid UserId,
    string FirstName,
    string LastName) : IntegrationEvent(Id, OccurredOnUtc);
