namespace Orbit.Modules.Orders.Domain.Abstractions;

public interface IOrdersUnitOfWork
{
    Task<int> SaveChangesAsync(CancellationToken cancellationToken = default);
}
