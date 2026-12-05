using FluentValidation;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.EntityFrameworkCore;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using ModularMonolith.Modules.Catalog.Database;
using ModularMonolith.Modules.Catalog.Domain.Categories;
using ModularMonolith.Modules.Catalog.Domain.Products;

namespace ModularMonolith.Modules.Catalog.Features.Products;

public sealed record CreateProductCommand(
    Guid CategoryId,
    string Sku,
    string Name,
    string Description,
    decimal UnitPrice,
    string Currency,
    int WeightGrams,
    int InitialStockQuantity,
    int ReorderThreshold,
    bool PublishImmediately);

internal sealed class CreateProductCommandHandler(
    TimeProvider timeProvider,
    IValidator<CreateProductCommand> validator,
    CatalogDbContext dbContext)
{
    public async Task<Result<Guid>> Handle(CreateProductCommand command, CancellationToken cancellationToken = default)
    {
        if (await validator.ValidateToErrorAsync(command, cancellationToken) is Error validationError)
        {
            return validationError;
        }

        Category? category = await dbContext.Categories.SingleOrDefaultAsync(c => c.Id == command.CategoryId, cancellationToken);
        if (category is null)
        {
            return Result.Failure<Guid>(CatalogErrors.CategoryNotFound(command.CategoryId));
        }

        string normalizedSku = command.Sku.Trim().ToUpperInvariant();
        if (await dbContext.Products.AnyAsync(p => p.Sku == normalizedSku, cancellationToken))
        {
            return Result.Failure<Guid>(CatalogErrors.DuplicateSku(normalizedSku));
        }

        DateTime now = timeProvider.GetUtcNow().UtcDateTime;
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

        dbContext.Products.Add(product);
        await dbContext.SaveChangesAsync(cancellationToken);

        return product.Id;
    }
}

internal sealed class CreateProductCommandValidator : AbstractValidator<CreateProductCommand>
{
    public CreateProductCommandValidator()
    {
        RuleFor(c => c.CategoryId).NotEmpty();
        RuleFor(c => c.Sku).NotEmpty().MaximumLength(40).Matches("^[a-zA-Z0-9-]+$");
        RuleFor(c => c.Name).NotEmpty().MaximumLength(200);
        RuleFor(c => c.Description).MaximumLength(2000);
        RuleFor(c => c.UnitPrice).GreaterThan(0);
        RuleFor(c => c.Currency).NotEmpty().Length(3);
        RuleFor(c => c.WeightGrams).GreaterThan(0);
        RuleFor(c => c.InitialStockQuantity).GreaterThanOrEqualTo(0);
        RuleFor(c => c.ReorderThreshold).GreaterThanOrEqualTo(0);
    }
}

internal static class CreateProductEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/catalog/products", async (
            Request request,
            CreateProductCommandHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result<Guid> result = await handler.Handle(
                new CreateProductCommand(
                    request.CategoryId,
                    request.Sku,
                    request.Name,
                    request.Description ?? string.Empty,
                    request.UnitPrice,
                    request.Currency ?? "USD",
                    request.WeightGrams,
                    request.InitialStockQuantity,
                    request.ReorderThreshold,
                    request.PublishImmediately),
                cancellationToken);

            return result.Match(
                id => Results.Created($"/api/catalog/products/{id}", new { productId = id }),
                ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyCatalog)
        .WithTags(Tags.Catalog);
    }

    internal sealed record Request(
        Guid CategoryId,
        string Sku,
        string Name,
        string? Description,
        decimal UnitPrice,
        string? Currency,
        int WeightGrams,
        int InitialStockQuantity = 0,
        int ReorderThreshold = 5,
        bool PublishImmediately = true);
}
