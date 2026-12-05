using Orbit.Common.EventBus;

namespace Orbit.Modules.Users.Contracts;

public sealed record UserRegisteredIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid UserId,
    string Email,
    string FirstName,
    string LastName) : IntegrationEvent(Id, OccurredOnUtc);
