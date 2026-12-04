namespace Orbit.Modules.Users.Application.Authentication.LoginUser;

public sealed record AuthTokenResponse(
    string AccessToken,
    Guid UserId,
    string Email,
    string FirstName,
    string LastName,
    IReadOnlyCollection<string> Roles,
    IReadOnlyCollection<string> Permissions);
