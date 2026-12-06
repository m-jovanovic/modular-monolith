using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.ChangeTracking;
using ModularMonolith.Common.Inbox;
using ModularMonolith.Common.Outbox;
using ModularMonolith.Modules.Users.Domain.Users;

namespace ModularMonolith.Modules.Users.Database;

public sealed class UsersDbContext(DbContextOptions<UsersDbContext> options) : DbContext(options)
{
    internal DbSet<User> Users => Set<User>();

    internal void AddUser(User user)
    {
        foreach (Role role in user.Roles)
        {
            Attach(role);
        }

        Users.Add(user);
    }

    protected override void OnModelCreating(ModelBuilder modelBuilder)
    {
        modelBuilder.HasDefaultSchema(Schemas.Users);

        modelBuilder.ApplyConfiguration(new OutboxMessageConfiguration());
        modelBuilder.ApplyConfiguration(new OutboxMessageConsumerConfiguration());
        modelBuilder.ApplyConfiguration(new InboxMessageConfiguration());
        modelBuilder.ApplyConfiguration(new InboxMessageConsumerConfiguration());

        modelBuilder.ApplyConfiguration(new PermissionConfiguration());
        modelBuilder.ApplyConfiguration(new RoleConfiguration());
        modelBuilder.ApplyConfiguration(new UserConfiguration());
    }

    public override Task<int> SaveChangesAsync(CancellationToken cancellationToken = default)
    {
        ChangeTracker.DetectChanges();
        foreach (EntityEntry<Role> roleEntry in ChangeTracker.Entries<Role>())
        {
            if (roleEntry.State == EntityState.Added)
            {
                roleEntry.State = EntityState.Unchanged;
            }
        }

        return base.SaveChangesAsync(cancellationToken);
    }
}
