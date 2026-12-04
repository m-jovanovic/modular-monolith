namespace Orbit.Modules.Catalog.Domain.Abstractions;

public interface ICatalogUnitOfWork
{
    Task<int> SaveChangesAsync(CancellationToken cancellationToken = default);
}
