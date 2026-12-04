using Orbit.Common.Domain;

namespace Orbit.Modules.Users.Domain.Users;

public sealed record UserProfileUpdatedDomainEvent(Guid UserId, string FirstName, string LastName) : DomainEvent;
