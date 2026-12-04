namespace Orbit.Modules.Inventory.Domain.Abstractions;

public interface IInventoryUnitOfWork
{
    Task<T> RunInTransactionAsync<T>(Func<Task<T>> work, CancellationToken cancellationToken);

    Task<int> SaveChangesAsync(CancellationToken cancellationToken = default);
}
