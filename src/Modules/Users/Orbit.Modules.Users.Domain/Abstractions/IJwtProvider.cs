namespace Orbit.Modules.Users.Domain.Abstractions;

public interface IJwtProvider
{
    string CreateToken(Guid userId, string identityId, string email, IEnumerable<string> roles);
}
