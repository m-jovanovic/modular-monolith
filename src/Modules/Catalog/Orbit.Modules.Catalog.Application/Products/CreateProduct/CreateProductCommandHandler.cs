using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Catalog.Domain.Abstractions;
using Orbit.Modules.Catalog.Domain.Categories;
using Orbit.Modules.Catalog.Domain.Products;

namespace Orbit.Modules.Catalog.Application.Products.CreateProduct;

internal sealed class CreateProductCommandHandler(
    ICategoryRepository categoryRepository,
    IProductRepository productRepository,
    IDateTimeProvider dateTimeProvider,
    ICatalogUnitOfWork unitOfWork) : ICommandHandler<CreateProductCommand, Guid>
{
    public async Task<Result<Guid>> Handle(CreateProductCommand command, CancellationToken cancellationToken = default)
    {
        Category? category = await categoryRepository.GetByIdAsync(command.CategoryId, cancellationToken);
        if (category is null)
        {
            return Result.Failure<Guid>(CatalogErrors.CategoryNotFound(command.CategoryId));
        }

        string normalizedSku = command.Sku.Trim().ToUpperInvariant();
        if (await productRepository.ExistsBySkuAsync(normalizedSku, cancellationToken))
        {
            return Result.Failure<Guid>(CatalogErrors.DuplicateSku(normalizedSku));
        }

        DateTime now = dateTimeProvider.UtcNow;
        Result<Product> productResult = Product.CreateDraft(
            command.CategoryId,
            normalizedSku,
            command.Name,
            command.Description,
            command.UnitPrice,
            command.Currency,
            command.WeightGrams,
            command.InitialStockQuantity,
            command.ReorderThreshold,
            now);

        if (productResult is not Product product)
        {
            return productResult.Error;
        }

        if (command.PublishImmediately)
        {
            Result publishResult = product.Publish(now);
            if (publishResult.IsFailure)
            {
                return Result.Failure<Guid>(publishResult.Error);
            }
        }

        productRepository.Insert(product);
        await unitOfWork.SaveChangesAsync(cancellationToken);

        return product.Id;
    }
}
