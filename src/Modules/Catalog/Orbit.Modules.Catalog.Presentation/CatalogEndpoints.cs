using System.Reflection;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Application.Paging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Catalog.Application;

namespace Orbit.Modules.Catalog.Presentation;

public static class AssemblyReference
{
    public static readonly Assembly Assembly = typeof(AssemblyReference).Assembly;
}

internal static class Tags
{
    internal const string Catalog = "Catalog";
}

internal static class Permissions
{
    internal const string ReadCatalog = "catalog:read";
    internal const string ModifyCatalog = "catalog:modify";
}

internal sealed class GetCategoriesEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/catalog/categories", async (
            IQueryHandler<GetCategoriesQuery, IReadOnlyCollection<CategoryResponse>> handler,
            CancellationToken cancellationToken) =>
        {
            Result<IReadOnlyCollection<CategoryResponse>> result =
                await handler.Handle(new GetCategoriesQuery(), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .AllowAnonymous()
        .WithTags(Tags.Catalog);
    }
}

internal sealed class CreateCategoryEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/catalog/categories", async (
            Request request,
            ICommandHandler<CreateCategoryCommand, Guid> handler,
            CancellationToken cancellationToken) =>
        {
            Result<Guid> result = await handler.Handle(
                new CreateCategoryCommand(request.Slug, request.Name, request.Description ?? string.Empty),
                cancellationToken);

            return result.Match(
                id => Results.Created($"/api/catalog/categories/{id}", new { categoryId = id }),
                ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyCatalog)
        .WithTags(Tags.Catalog);
    }

    internal sealed record Request(string Slug, string Name, string? Description);
}

internal sealed class SearchProductsEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/catalog/products", async (
            string? search,
            Guid? categoryId,
            string? status,
            int? page,
            int? pageSize,
            IQueryHandler<SearchProductsQuery, PagedList<ProductResponse>> handler,
            CancellationToken cancellationToken) =>
        {
            Result<PagedList<ProductResponse>> result = await handler.Handle(
                new SearchProductsQuery(search, categoryId, status, page ?? 1, pageSize ?? 25),
                cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .AllowAnonymous()
        .WithTags(Tags.Catalog);
    }
}

internal sealed class GetProductByIdEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/catalog/products/{id:guid}", async (
            Guid id,
            IQueryHandler<GetProductByIdQuery, ProductResponse> handler,
            CancellationToken cancellationToken) =>
        {
            Result<ProductResponse> result = await handler.Handle(new GetProductByIdQuery(id), cancellationToken);
            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .AllowAnonymous()
        .WithTags(Tags.Catalog);
    }
}

internal sealed class CreateProductEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/catalog/products", async (
            Request request,
            ICommandHandler<CreateProductCommand, Guid> handler,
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

internal sealed class PublishProductEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/catalog/products/{id:guid}/publish", async (
            Guid id,
            ICommandHandler<PublishProductCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(new PublishProductCommand(id), cancellationToken);
            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyCatalog)
        .WithTags(Tags.Catalog);
    }
}

internal sealed class UpdateProductDetailsEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPut("api/catalog/products/{id:guid}", async (
            Guid id,
            Request request,
            ICommandHandler<UpdateProductDetailsCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(
                new UpdateProductDetailsCommand(id, request.Name, request.Description ?? string.Empty, request.WeightGrams),
                cancellationToken);

            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyCatalog)
        .WithTags(Tags.Catalog);
    }

    internal sealed record Request(string Name, string? Description, int WeightGrams);
}

internal sealed class UpdateProductPriceEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPut("api/catalog/products/{id:guid}/price", async (
            Guid id,
            Request request,
            ICommandHandler<UpdateProductPriceCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(
                new UpdateProductPriceCommand(id, request.UnitPrice),
                cancellationToken);

            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyCatalog)
        .WithTags(Tags.Catalog);
    }

    internal sealed record Request(decimal UnitPrice);
}

internal sealed class DiscontinueProductEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/catalog/products/{id:guid}/discontinue", async (
            Guid id,
            ICommandHandler<DiscontinueProductCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(new DiscontinueProductCommand(id), cancellationToken);
            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyCatalog)
        .WithTags(Tags.Catalog);
    }
}
