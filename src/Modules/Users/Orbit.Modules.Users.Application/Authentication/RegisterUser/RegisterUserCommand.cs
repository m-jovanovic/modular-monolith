using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Users.Application.Authentication.RegisterUser;

public sealed record RegisterUserCommand(
    string Email,
    string Password,
    string FirstName,
    string LastName,
    string? RoleName = null) : ICommand<Guid>;
