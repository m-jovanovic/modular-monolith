namespace Orbit.Modules.Shipments.Domain.Abstractions;

public interface IShipmentsUnitOfWork
{
    Task<int> SaveChangesAsync(CancellationToken cancellationToken = default);
}
