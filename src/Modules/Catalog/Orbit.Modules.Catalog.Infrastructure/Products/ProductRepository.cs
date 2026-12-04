using Microsoft.EntityFrameworkCore;
using Orbit.Modules.Catalog.Domain.Products;

namespace Orbit.Modules.Catalog.Infrastructure.Products;

internal sealed class ProductRepository(CatalogDbContext dbContext) : IProductRepository
{
    public async Task<Product?> GetByIdAsync(Guid id, CancellationToken cancellationToken = default) =>
        await dbContext.Products.SingleOrDefaultAsync(p => p.Id == id, cancellationToken);

    public async Task<bool> ExistsBySkuAsync(string sku, CancellationToken cancellationToken = default) =>
        await dbContext.Products.AnyAsync(p => p.Sku == sku, cancellationToken);

    public void Insert(Product product) => dbContext.Products.Add(product);
}
