using ModularMonolith.Common.Domain;

namespace ModularMonolith.Modules.Users.Domain.Users;

public sealed record UserProfileUpdatedDomainEvent(Guid UserId, string FirstName, string LastName) : DomainEvent;
