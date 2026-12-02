# Vertical Slice C# Templates

## 1. Domain Aggregate & Domain Event (`*.Domain`)

```csharp
using Orbit.Common.Domain;

namespace Orbit.Modules.Catalog.Domain.Products;

public sealed record ProductActivatedDomainEvent(Guid ProductId, string Sku) : DomainEvent;

public sealed class Product : Entity
{
    private Product()
    {
        Sku = string.Empty;
    }

    public Guid Id { get; private set; }
    public string Sku { get; private set; }
    public bool IsActive { get; private set; }

    public Result Activate()
    {
        if (IsActive)
        {
            return Result.Failure(Error.Conflict("Catalog.AlreadyActive", "Product is already active."));
        }

        IsActive = true;
        Raise(new ProductActivatedDomainEvent(Id, Sku));
        return Result.Success();
    }
}
```

## 2. Command, Validator & Handler (`*.Application`)

```csharp
using FluentValidation;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;

public sealed record ActivateProductCommand(Guid ProductId) : ICommand;

internal sealed class ActivateProductCommandValidator : AbstractValidator<ActivateProductCommand>
{
    public ActivateProductCommandValidator()
    {
        RuleFor(x => x.ProductId).NotEmpty();
    }
}

internal sealed class ActivateProductCommandHandler(
    IProductRepository repository,
    ICatalogUnitOfWork unitOfWork) : ICommandHandler<ActivateProductCommand>
{
    public async Task<Result> Handle(ActivateProductCommand command, CancellationToken cancellationToken = default)
    {
        Product? product = await repository.GetByIdAsync(command.ProductId, cancellationToken);
        if (product is null)
        {
            return Result.Failure(Error.NotFound("Catalog.NotFound", $"Product '{command.ProductId}' not found."));
        }

        Result result = product.Activate();
        if (result.IsFailure)
        {
            return result;
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
```

## 3. Schema-Qualified Dapper Query (`*.Application`)

```csharp
using System.Data.Common;
using Dapper;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;

public sealed record ProductSummaryResponse(Guid Id, string Sku, bool IsActive);
public sealed record GetProductSummaryQuery(Guid ProductId) : IQuery<ProductSummaryResponse>;

internal sealed class GetProductSummaryQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetProductSummaryQuery, ProductSummaryResponse>
{
    public async Task<Result<ProductSummaryResponse>> Handle(
        GetProductSummaryQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                p.id AS Id,
                p.sku AS Sku,
                p.is_active AS IsActive
            FROM catalog.products p
            WHERE p.id = @ProductId
            """;

        ProductSummaryResponse? row = await connection.QuerySingleOrDefaultAsync<ProductSummaryResponse>(sql, query);
        return row is null
            ? Result.Failure<ProductSummaryResponse>(Error.NotFound("Catalog.NotFound", "Not found."))
            : row;
    }
}
```

## 4. Minimal API Endpoint (`*.Presentation`)

```csharp
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;

internal sealed class ActivateProductEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/catalog/products/{id:guid}/activate", async (
            Guid id,
            ICommandHandler<ActivateProductCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(new ActivateProductCommand(id), cancellationToken);
            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyCatalog)
        .WithTags(Tags.Catalog);
    }
}
```
