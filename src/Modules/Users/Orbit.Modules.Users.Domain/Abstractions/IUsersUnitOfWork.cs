namespace Orbit.Modules.Users.Domain.Abstractions;

public interface IUsersUnitOfWork
{
    Task<int> SaveChangesAsync(CancellationToken cancellationToken = default);
}
