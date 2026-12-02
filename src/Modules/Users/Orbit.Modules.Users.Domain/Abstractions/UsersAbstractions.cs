namespace Orbit.Modules.Users.Domain.Abstractions;

public interface IUsersUnitOfWork
{
    Task<int> SaveChangesAsync(CancellationToken cancellationToken = default);
}

public interface IPasswordHasher
{
    string Hash(string password);

    bool Verify(string password, string passwordHash);
}

public interface IJwtProvider
{
    string CreateToken(Guid userId, string identityId, string email, IEnumerable<string> roles);
}
