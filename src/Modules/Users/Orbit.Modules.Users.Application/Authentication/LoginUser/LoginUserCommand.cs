using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Users.Application.Authentication.LoginUser;

public sealed record LoginUserCommand(string Email, string Password) : ICommand<AuthTokenResponse>;
