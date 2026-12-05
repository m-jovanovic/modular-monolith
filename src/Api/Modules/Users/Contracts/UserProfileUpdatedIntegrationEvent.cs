using Orbit.Common.EventBus;

namespace Orbit.Modules.Users.Contracts;

public sealed record UserProfileUpdatedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid UserId,
    string FirstName,
    string LastName) : IntegrationEvent(Id, OccurredOnUtc);
