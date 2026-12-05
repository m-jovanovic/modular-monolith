using Microsoft.EntityFrameworkCore;
using Orbit.Modules.Catalog.Contracts;
using Orbit.Modules.Catalog.Database;
using Orbit.Modules.Catalog.Domain.Products;

namespace Orbit.Modules.Catalog.Features.Products;

internal sealed class CatalogPublicApi(CatalogDbContext dbContext) : ICatalogPublicApi
{
    public async Task<IReadOnlyDictionary<Guid, ProductSnapshot>> GetActiveProductsByIdsAsync(
        IReadOnlyCollection<Guid> productIds,
        CancellationToken cancellationToken = default)
    {
        if (productIds.Count == 0)
        {
            return new Dictionary<Guid, ProductSnapshot>();
        }

        List<ProductSnapshot> activeProducts = await dbContext.Products
            .AsNoTracking()
            .Where(p => productIds.Contains(p.Id) && p.Status == ProductStatus.Active)
            .Select(p => new ProductSnapshot(
                p.Id,
                p.Sku,
                p.Name,
                p.UnitPrice,
                p.Currency,
                p.WeightGrams))
            .ToListAsync(cancellationToken);

        return activeProducts.ToDictionary(p => p.ProductId);
    }
}
