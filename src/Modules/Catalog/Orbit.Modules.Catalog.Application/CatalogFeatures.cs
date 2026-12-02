using System.Data.Common;
using System.Reflection;
using Dapper;
using FluentValidation;
using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Application.Paging;
using Orbit.Common.Domain;
using Orbit.Modules.Catalog.Domain.Products;
using Orbit.Modules.Catalog.IntegrationEvents;

namespace Orbit.Modules.Catalog.Application;

public static class AssemblyReference
{
    public static readonly Assembly Assembly = typeof(AssemblyReference).Assembly;
}

public sealed record CategoryResponse(
    Guid Id,
    string Slug,
    string Name,
    string Description,
    int ProductCount,
    DateTime CreatedAtUtc);

public sealed record ProductResponse(
    Guid Id,
    Guid CategoryId,
    string CategoryName,
    string Sku,
    string Name,
    string Description,
    decimal UnitPrice,
    string Currency,
    int WeightGrams,
    int InitialStockQuantity,
    int ReorderThreshold,
    string Status,
    DateTime CreatedAtUtc,
    DateTime UpdatedAtUtc);

// 1. CreateCategory
public sealed record CreateCategoryCommand(string Slug, string Name, string Description) : ICommand<Guid>;

internal sealed class CreateCategoryCommandValidator : AbstractValidator<CreateCategoryCommand>
{
    public CreateCategoryCommandValidator()
    {
        RuleFor(c => c.Slug).NotEmpty().MaximumLength(80).Matches("^[a-zA-Z0-9-]+$");
        RuleFor(c => c.Name).NotEmpty().MaximumLength(120);
        RuleFor(c => c.Description).MaximumLength(500);
    }
}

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

        if (categoryResult.IsFailure)
        {
            return Result.Failure<Guid>(categoryResult.Error);
        }

        categoryRepository.Insert(categoryResult.Value);
        await unitOfWork.SaveChangesAsync(cancellationToken);

        return categoryResult.Value.Id;
    }
}

// 2. GetCategoriesQuery
public sealed record GetCategoriesQuery : IQuery<IReadOnlyCollection<CategoryResponse>>;

internal sealed class GetCategoriesQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetCategoriesQuery, IReadOnlyCollection<CategoryResponse>>
{
    public async Task<Result<IReadOnlyCollection<CategoryResponse>>> Handle(
        GetCategoriesQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                c.id AS Id,
                c.slug AS Slug,
                c.name AS Name,
                c.description AS Description,
                COUNT(p.id)::int AS ProductCount,
                c.created_at_utc AS CreatedAtUtc
            FROM catalog.categories c
            LEFT JOIN catalog.products p ON p.category_id = c.id
            GROUP BY c.id, c.slug, c.name, c.description, c.created_at_utc
            ORDER BY c.name ASC
            """;

        CategoryResponse[] categories = (await connection.QueryAsync<CategoryResponse>(sql)).ToArray();
        return Result.Success<IReadOnlyCollection<CategoryResponse>>(categories);
    }
}

// 3. CreateProduct (optionally publish immediately)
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
    bool PublishImmediately) : ICommand<Guid>;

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

        if (productResult.IsFailure)
        {
            return Result.Failure<Guid>(productResult.Error);
        }

        Product product = productResult.Value;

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

// 4. PublishProduct
public sealed record PublishProductCommand(Guid ProductId) : ICommand;

internal sealed class PublishProductCommandValidator : AbstractValidator<PublishProductCommand>
{
    public PublishProductCommandValidator() => RuleFor(c => c.ProductId).NotEmpty();
}

internal sealed class PublishProductCommandHandler(
    IProductRepository productRepository,
    IDateTimeProvider dateTimeProvider,
    ICatalogUnitOfWork unitOfWork) : ICommandHandler<PublishProductCommand>
{
    public async Task<Result> Handle(PublishProductCommand command, CancellationToken cancellationToken = default)
    {
        Product? product = await productRepository.GetByIdAsync(command.ProductId, cancellationToken);
        if (product is null)
        {
            return Result.Failure(CatalogErrors.ProductNotFound(command.ProductId));
        }

        Result result = product.Publish(dateTimeProvider.UtcNow);
        if (result.IsFailure)
        {
            return result;
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

// 5. UpdateProductDetails & UpdateProductPrice & DiscontinueProduct
public sealed record UpdateProductDetailsCommand(
    Guid ProductId,
    string Name,
    string Description,
    int WeightGrams) : ICommand;

internal sealed class UpdateProductDetailsCommandValidator : AbstractValidator<UpdateProductDetailsCommand>
{
    public UpdateProductDetailsCommandValidator()
    {
        RuleFor(c => c.ProductId).NotEmpty();
        RuleFor(c => c.Name).NotEmpty().MaximumLength(200);
        RuleFor(c => c.Description).MaximumLength(2000);
        RuleFor(c => c.WeightGrams).GreaterThan(0);
    }
}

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

public sealed record UpdateProductPriceCommand(Guid ProductId, decimal UnitPrice) : ICommand;

internal sealed class UpdateProductPriceCommandValidator : AbstractValidator<UpdateProductPriceCommand>
{
    public UpdateProductPriceCommandValidator()
    {
        RuleFor(c => c.ProductId).NotEmpty();
        RuleFor(c => c.UnitPrice).GreaterThan(0);
    }
}

internal sealed class UpdateProductPriceCommandHandler(
    IProductRepository productRepository,
    IDateTimeProvider dateTimeProvider,
    ICatalogUnitOfWork unitOfWork) : ICommandHandler<UpdateProductPriceCommand>
{
    public async Task<Result> Handle(UpdateProductPriceCommand command, CancellationToken cancellationToken = default)
    {
        Product? product = await productRepository.GetByIdAsync(command.ProductId, cancellationToken);
        if (product is null)
        {
            return Result.Failure(CatalogErrors.ProductNotFound(command.ProductId));
        }

        Result result = product.UpdatePrice(command.UnitPrice, dateTimeProvider.UtcNow);
        if (result.IsFailure)
        {
            return result;
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

public sealed record DiscontinueProductCommand(Guid ProductId) : ICommand;

internal sealed class DiscontinueProductCommandValidator : AbstractValidator<DiscontinueProductCommand>
{
    public DiscontinueProductCommandValidator() => RuleFor(c => c.ProductId).NotEmpty();
}

internal sealed class DiscontinueProductCommandHandler(
    IProductRepository productRepository,
    IDateTimeProvider dateTimeProvider,
    ICatalogUnitOfWork unitOfWork) : ICommandHandler<DiscontinueProductCommand>
{
    public async Task<Result> Handle(DiscontinueProductCommand command, CancellationToken cancellationToken = default)
    {
        Product? product = await productRepository.GetByIdAsync(command.ProductId, cancellationToken);
        if (product is null)
        {
            return Result.Failure(CatalogErrors.ProductNotFound(command.ProductId));
        }

        Result result = product.Discontinue(dateTimeProvider.UtcNow);
        if (result.IsFailure)
        {
            return result;
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

// 6. Domain Event -> Integration Event Handlers
internal sealed class ProductPublishedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<ProductPublishedDomainEvent>
{
    public override async Task Handle(
        ProductPublishedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new ProductPublishedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ProductId,
                domainEvent.Sku,
                domainEvent.Name,
                domainEvent.UnitPrice,
                domainEvent.Currency,
                domainEvent.InitialStockQuantity,
                domainEvent.ReorderThreshold),
            cancellationToken);
    }
}

internal sealed class ProductPriceUpdatedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<ProductPriceUpdatedDomainEvent>
{
    public override async Task Handle(
        ProductPriceUpdatedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new ProductPriceUpdatedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ProductId,
                domainEvent.Sku,
                domainEvent.PreviousUnitPrice,
                domainEvent.NewUnitPrice,
                domainEvent.Currency),
            cancellationToken);
    }
}

internal sealed class ProductDiscontinuedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<ProductDiscontinuedDomainEvent>
{
    public override async Task Handle(
        ProductDiscontinuedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new ProductDiscontinuedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ProductId,
                domainEvent.Sku),
            cancellationToken);
    }
}

// 7. GetProductByIdQuery & SearchProductsQuery (Dapper strictly scoped to catalog schema)
public sealed record GetProductByIdQuery(Guid ProductId) : IQuery<ProductResponse>;

internal sealed class GetProductByIdQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetProductByIdQuery, ProductResponse>
{
    public async Task<Result<ProductResponse>> Handle(
        GetProductByIdQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                p.id AS Id,
                p.category_id AS CategoryId,
                c.name AS CategoryName,
                p.sku AS Sku,
                p.name AS Name,
                p.description AS Description,
                p.unit_price AS UnitPrice,
                p.currency AS Currency,
                p.weight_grams AS WeightGrams,
                p.initial_stock_quantity AS InitialStockQuantity,
                p.reorder_threshold AS ReorderThreshold,
                p.status AS Status,
                p.created_at_utc AS CreatedAtUtc,
                p.updated_at_utc AS UpdatedAtUtc
            FROM catalog.products p
            JOIN catalog.categories c ON c.id = p.category_id
            WHERE p.id = @ProductId
            """;

        ProductResponse? product = await connection.QuerySingleOrDefaultAsync<ProductResponse>(sql, query);
        return product is null
            ? Result.Failure<ProductResponse>(CatalogErrors.ProductNotFound(query.ProductId))
            : product;
    }
}

public sealed record SearchProductsQuery(
    string? SearchTerm,
    Guid? CategoryId,
    string? Status,
    int Page = 1,
    int PageSize = 25) : IQuery<PagedList<ProductResponse>>;

internal sealed class SearchProductsQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<SearchProductsQuery, PagedList<ProductResponse>>
{
    public async Task<Result<PagedList<ProductResponse>>> Handle(
        SearchProductsQuery query,
        CancellationToken cancellationToken = default)
    {
        int page = Math.Max(1, query.Page);
        int pageSize = Math.Clamp(query.PageSize, 1, 100);
        int offset = (page - 1) * pageSize;

        string? searchPattern = string.IsNullOrWhiteSpace(query.SearchTerm)
            ? null
            : $"%{query.SearchTerm.Trim()}%";

        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT COUNT(*)::int
            FROM catalog.products p
            WHERE (@CategoryId IS NULL OR p.category_id = @CategoryId)
              AND (@Status IS NULL OR p.status = @Status)
              AND (@SearchPattern IS NULL OR p.name ILIKE @SearchPattern OR p.sku ILIKE @SearchPattern);

            SELECT
                p.id AS Id,
                p.category_id AS CategoryId,
                c.name AS CategoryName,
                p.sku AS Sku,
                p.name AS Name,
                p.description AS Description,
                p.unit_price AS UnitPrice,
                p.currency AS Currency,
                p.weight_grams AS WeightGrams,
                p.initial_stock_quantity AS InitialStockQuantity,
                p.reorder_threshold AS ReorderThreshold,
                p.status AS Status,
                p.created_at_utc AS CreatedAtUtc,
                p.updated_at_utc AS UpdatedAtUtc
            FROM catalog.products p
            JOIN catalog.categories c ON c.id = p.category_id
            WHERE (@CategoryId IS NULL OR p.category_id = @CategoryId)
              AND (@Status IS NULL OR p.status = @Status)
              AND (@SearchPattern IS NULL OR p.name ILIKE @SearchPattern OR p.sku ILIKE @SearchPattern)
            ORDER BY p.created_at_utc DESC
            LIMIT @PageSize OFFSET @Offset;
            """;

        await using SqlMapper.GridReader multi = await connection.QueryMultipleAsync(
            sql,
            new
            {
                query.CategoryId,
                Status = string.IsNullOrWhiteSpace(query.Status) ? null : query.Status.Trim(),
                SearchPattern = searchPattern,
                PageSize = pageSize,
                Offset = offset
            });

        int totalCount = await multi.ReadSingleAsync<int>();
        ProductResponse[] items = (await multi.ReadAsync<ProductResponse>()).ToArray();

        return new PagedList<ProductResponse>(items, page, pageSize, totalCount);
    }
}
