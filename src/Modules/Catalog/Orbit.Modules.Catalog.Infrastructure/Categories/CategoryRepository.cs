using Microsoft.EntityFrameworkCore;
using Orbit.Modules.Catalog.Domain.Categories;

namespace Orbit.Modules.Catalog.Infrastructure.Categories;

internal sealed class CategoryRepository(CatalogDbContext dbContext) : ICategoryRepository
{
    public async Task<Category?> GetByIdAsync(Guid id, CancellationToken cancellationToken = default) =>
        await dbContext.Categories.SingleOrDefaultAsync(c => c.Id == id, cancellationToken);

    public async Task<bool> ExistsBySlugAsync(string slug, CancellationToken cancellationToken = default) =>
        await dbContext.Categories.AnyAsync(c => c.Slug == slug, cancellationToken);

    public void Insert(Category category) => dbContext.Categories.Add(category);
}
