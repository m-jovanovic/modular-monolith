using Orbit.Common.Domain;

namespace Orbit.Modules.Users.Domain.Users;

public sealed record UserRegisteredDomainEvent(Guid UserId) : DomainEvent;
