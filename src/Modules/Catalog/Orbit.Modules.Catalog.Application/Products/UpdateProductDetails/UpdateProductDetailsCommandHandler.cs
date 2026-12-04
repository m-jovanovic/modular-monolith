using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Catalog.Domain.Abstractions;
using Orbit.Modules.Catalog.Domain.Products;

namespace Orbit.Modules.Catalog.Application.Products.UpdateProductDetails;

internal sealed class UpdateProductDetailsCommandHandler(
    IProductRepository productRepository,
    IDateTimeProvider dateTimeProvider,
    ICatalogUnitOfWork unitOfWork) : ICommandHandler<UpdateProductDetailsCommand>
{
    public async Task<Result> Handle(
        UpdateProductDetailsCommand command,
        CancellationToken cancellationToken = default)
    {
        Product? product = await productRepository.GetByIdAsync(command.ProductId, cancellationToken);
        if (product is null)
        {
            return Result.Failure(CatalogErrors.ProductNotFound(command.ProductId));
        }

        Result result = product.UpdateDetails(
            command.Name,
            command.Description,
            command.WeightGrams,
            dateTimeProvider.UtcNow);

        if (result.IsFailure)
        {
            return result;
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
