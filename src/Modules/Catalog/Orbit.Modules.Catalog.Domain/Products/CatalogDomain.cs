using Orbit.Common.Domain;

namespace Orbit.Modules.Catalog.Domain.Products;

public enum ProductStatus
{
    Draft = 0,
    Active = 1,
    Discontinued = 2
}

public sealed record ProductPublishedDomainEvent(
    Guid ProductId,
    string Sku,
    string Name,
    decimal UnitPrice,
    string Currency,
    int InitialStockQuantity,
    int ReorderThreshold) : DomainEvent;

public sealed record ProductPriceUpdatedDomainEvent(
    Guid ProductId,
    string Sku,
    decimal PreviousUnitPrice,
    decimal NewUnitPrice,
    string Currency) : DomainEvent;

public sealed record ProductDiscontinuedDomainEvent(Guid ProductId, string Sku) : DomainEvent;

public static class CatalogErrors
{
    public static Error CategoryNotFound(Guid categoryId) =>
        Error.NotFound("Catalog.CategoryNotFound", $"Category '{categoryId}' was not found.");

    public static readonly Error CategorySlugAlreadyExists =
        Error.Conflict("Catalog.CategorySlugExists", "A category with the same slug already exists.");

    public static Error ProductNotFound(Guid productId) =>
        Error.NotFound("Catalog.ProductNotFound", $"Product '{productId}' was not found.");

    public static Error DuplicateSku(string sku) =>
        Error.Conflict("Catalog.DuplicateSku", $"A product with SKU '{sku}' already exists.");

    public static readonly Error NonPositivePrice =
        Error.Problem("Catalog.NonPositivePrice", "Unit price must be greater than zero.");

    public static readonly Error CannotPublishDiscontinuedProduct =
        Error.Problem("Catalog.CannotPublishDiscontinued", "A discontinued product cannot be republished.");

    public static readonly Error ProductAlreadyPublished =
        Error.Conflict("Catalog.AlreadyPublished", "Product is already active in the catalog.");

    public static readonly Error CannotModifyDiscontinuedProduct =
        Error.Problem("Catalog.ProductDiscontinued", "Discontinued products cannot be modified.");

    public static readonly Error ProductNotActiveForDiscontinue =
        Error.Problem("Catalog.NotActive", "Only active or draft products can be discontinued.");
}

public sealed class Category : Entity
{
    private Category()
    {
        Slug = string.Empty;
        Name = string.Empty;
        Description = string.Empty;
    }

    public Guid Id { get; private set; }

    public string Slug { get; private set; }

    public string Name { get; private set; }

    public string Description { get; private set; }

    public DateTime CreatedAtUtc { get; private set; }

    public static Result<Category> Create(string slug, string name, string description, DateTime createdAtUtc)
    {
        if (string.IsNullOrWhiteSpace(slug) || string.IsNullOrWhiteSpace(name))
        {
            return Result.Failure<Category>(
                Error.Problem("Catalog.InvalidCategory", "Category slug and name are required."));
        }

        return new Category
        {
            Id = Guid.NewGuid(),
            Slug = slug.Trim().ToLowerInvariant(),
            Name = name.Trim(),
            Description = description.Trim(),
            CreatedAtUtc = createdAtUtc
        };
    }
}

public sealed class Product : Entity
{
    private Product()
    {
        Sku = string.Empty;
        Name = string.Empty;
        Description = string.Empty;
        Currency = "USD";
    }

    public Guid Id { get; private set; }

    public Guid CategoryId { get; private set; }

    public string Sku { get; private set; }

    public string Name { get; private set; }

    public string Description { get; private set; }

    public decimal UnitPrice { get; private set; }

    public string Currency { get; private set; }

    public int WeightGrams { get; private set; }

    public int InitialStockQuantity { get; private set; }

    public int ReorderThreshold { get; private set; }

    public ProductStatus Status { get; private set; }

    public DateTime CreatedAtUtc { get; private set; }

    public DateTime UpdatedAtUtc { get; private set; }

    public static Result<Product> CreateDraft(
        Guid categoryId,
        string sku,
        string name,
        string description,
        decimal unitPrice,
        string currency,
        int weightGrams,
        int initialStockQuantity,
        int reorderThreshold,
        DateTime createdAtUtc)
    {
        if (unitPrice <= 0)
        {
            return Result.Failure<Product>(CatalogErrors.NonPositivePrice);
        }

        return new Product
        {
            Id = Guid.NewGuid(),
            CategoryId = categoryId,
            Sku = sku.Trim().ToUpperInvariant(),
            Name = name.Trim(),
            Description = description.Trim(),
            UnitPrice = decimal.Round(unitPrice, 2),
            Currency = string.IsNullOrWhiteSpace(currency) ? "USD" : currency.Trim().ToUpperInvariant(),
            WeightGrams = Math.Max(1, weightGrams),
            InitialStockQuantity = Math.Max(0, initialStockQuantity),
            ReorderThreshold = Math.Max(0, reorderThreshold),
            Status = ProductStatus.Draft,
            CreatedAtUtc = createdAtUtc,
            UpdatedAtUtc = createdAtUtc
        };
    }

    public Result Publish(DateTime utcNow)
    {
        if (Status == ProductStatus.Discontinued)
        {
            return Result.Failure(CatalogErrors.CannotPublishDiscontinuedProduct);
        }

        if (Status == ProductStatus.Active)
        {
            return Result.Failure(CatalogErrors.ProductAlreadyPublished);
        }

        if (UnitPrice <= 0)
        {
            return Result.Failure(CatalogErrors.NonPositivePrice);
        }

        Status = ProductStatus.Active;
        UpdatedAtUtc = utcNow;

        Raise(new ProductPublishedDomainEvent(
            Id,
            Sku,
            Name,
            UnitPrice,
            Currency,
            InitialStockQuantity,
            ReorderThreshold));

        return Result.Success();
    }

    public Result UpdateDetails(string name, string description, int weightGrams, DateTime utcNow)
    {
        if (Status == ProductStatus.Discontinued)
        {
            return Result.Failure(CatalogErrors.CannotModifyDiscontinuedProduct);
        }

        Name = name.Trim();
        Description = description.Trim();
        WeightGrams = Math.Max(1, weightGrams);
        UpdatedAtUtc = utcNow;

        return Result.Success();
    }

    public Result UpdatePrice(decimal newUnitPrice, DateTime utcNow)
    {
        if (Status == ProductStatus.Discontinued)
        {
            return Result.Failure(CatalogErrors.CannotModifyDiscontinuedProduct);
        }

        if (newUnitPrice <= 0)
        {
            return Result.Failure(CatalogErrors.NonPositivePrice);
        }

        decimal rounded = decimal.Round(newUnitPrice, 2);
        if (UnitPrice == rounded)
        {
            return Result.Success();
        }

        decimal previousPrice = UnitPrice;
        UnitPrice = rounded;
        UpdatedAtUtc = utcNow;

        if (Status == ProductStatus.Active)
        {
            Raise(new ProductPriceUpdatedDomainEvent(Id, Sku, previousPrice, UnitPrice, Currency));
        }

        return Result.Success();
    }

    public Result Discontinue(DateTime utcNow)
    {
        if (Status == ProductStatus.Discontinued)
        {
            return Result.Failure(CatalogErrors.ProductNotActiveForDiscontinue);
        }

        bool wasActive = Status == ProductStatus.Active;
        Status = ProductStatus.Discontinued;
        UpdatedAtUtc = utcNow;

        if (wasActive)
        {
            Raise(new ProductDiscontinuedDomainEvent(Id, Sku));
        }

        return Result.Success();
    }
}

public interface ICategoryRepository
{
    Task<Category?> GetByIdAsync(Guid id, CancellationToken cancellationToken = default);

    Task<bool> ExistsBySlugAsync(string slug, CancellationToken cancellationToken = default);

    void Insert(Category category);
}

public interface IProductRepository
{
    Task<Product?> GetByIdAsync(Guid id, CancellationToken cancellationToken = default);

    Task<bool> ExistsBySkuAsync(string sku, CancellationToken cancellationToken = default);

    void Insert(Product product);
}

public interface ICatalogUnitOfWork
{
    Task<int> SaveChangesAsync(CancellationToken cancellationToken = default);
}
