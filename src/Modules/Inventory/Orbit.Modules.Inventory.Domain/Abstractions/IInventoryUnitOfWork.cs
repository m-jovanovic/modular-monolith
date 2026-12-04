namespace Orbit.Modules.Inventory.Domain.Abstractions;

public interface IInventoryUnitOfWork
{
    Task<int> SaveChangesAsync(CancellationToken cancellationToken = default);
}
