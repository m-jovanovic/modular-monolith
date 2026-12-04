using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Users.Application.Authentication.ProvisionExternalUser;

public sealed record ProvisionExternalUserCommand(
    string IdentityId,
    string Email,
    string FirstName,
    string LastName) : ICommand<Guid>;
