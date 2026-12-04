using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Catalog.Domain.Abstractions;
using Orbit.Modules.Catalog.Domain.Categories;
using Orbit.Modules.Catalog.Domain.Products;

namespace Orbit.Modules.Catalog.Application.Categories.CreateCategory;

internal sealed class CreateCategoryCommandHandler(
    ICategoryRepository categoryRepository,
    IDateTimeProvider dateTimeProvider,
    ICatalogUnitOfWork unitOfWork) : ICommandHandler<CreateCategoryCommand, Guid>
{
    public async Task<Result<Guid>> Handle(CreateCategoryCommand command, CancellationToken cancellationToken = default)
    {
        string slug = command.Slug.Trim().ToLowerInvariant();
        if (await categoryRepository.ExistsBySlugAsync(slug, cancellationToken))
        {
            return Result.Failure<Guid>(CatalogErrors.CategorySlugAlreadyExists);
        }

        Result<Category> categoryResult = Category.Create(
            slug,
            command.Name,
            command.Description,
            dateTimeProvider.UtcNow);

        if (categoryResult is not Category category)
        {
            return categoryResult.Error;
        }

        categoryRepository.Insert(category);
        await unitOfWork.SaveChangesAsync(cancellationToken);

        return category.Id;
    }
}
