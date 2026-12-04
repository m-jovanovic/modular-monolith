using Microsoft.EntityFrameworkCore;
using Orbit.Modules.Users.Domain.Users;

namespace Orbit.Modules.Users.Infrastructure.Users;

internal sealed class UserRepository(UsersDbContext dbContext) : IUserRepository
{
    public async Task<User?> GetByIdAsync(Guid id, CancellationToken cancellationToken = default) =>
        await dbContext.Users
            .Include(u => u.Roles)
            .SingleOrDefaultAsync(u => u.Id == id, cancellationToken);

    public async Task<User?> GetByIdentityIdAsync(string identityId, CancellationToken cancellationToken = default) =>
        await dbContext.Users
            .Include(u => u.Roles)
            .SingleOrDefaultAsync(u => u.IdentityId == identityId, cancellationToken);

    public async Task<User?> GetByEmailAsync(string email, CancellationToken cancellationToken = default) =>
        await dbContext.Users
            .Include(u => u.Roles)
            .SingleOrDefaultAsync(u => u.Email == email, cancellationToken);

    public async Task<bool> ExistsByEmailAsync(string email, CancellationToken cancellationToken = default) =>
        await dbContext.Users.AnyAsync(u => u.Email == email, cancellationToken);

    public void Insert(User user)
    {
        foreach (Role role in user.Roles)
        {
            dbContext.Attach(role);
        }

        dbContext.Users.Add(user);
    }
}
