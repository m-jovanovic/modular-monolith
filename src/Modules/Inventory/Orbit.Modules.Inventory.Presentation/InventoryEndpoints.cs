using System.Reflection;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Inventory.Application;

namespace Orbit.Modules.Inventory.Presentation;

public static class AssemblyReference
{
    public static readonly Assembly Assembly = typeof(AssemblyReference).Assembly;
}

internal static class Tags
{
    internal const string Inventory = "Inventory";
}

internal static class Permissions
{
    internal const string ReadInventory = "inventory:read";
    internal const string ModifyInventory = "inventory:modify";
}

internal sealed class GetStockItemsEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/inventory/stock", async (
            bool? lowStockOnly,
            IQueryHandler<GetStockItemsQuery, IReadOnlyCollection<StockItemResponse>> handler,
            CancellationToken cancellationToken) =>
        {
            Result<IReadOnlyCollection<StockItemResponse>> result =
                await handler.Handle(new GetStockItemsQuery(lowStockOnly ?? false), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .AllowAnonymous()
        .WithTags(Tags.Inventory);
    }
}

internal sealed class GetStockByProductEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/inventory/stock/{productId:guid}", async (
            Guid productId,
            IQueryHandler<GetStockByProductQuery, StockItemResponse> handler,
            CancellationToken cancellationToken) =>
        {
            Result<StockItemResponse> result =
                await handler.Handle(new GetStockByProductQuery(productId), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .AllowAnonymous()
        .WithTags(Tags.Inventory);
    }
}

internal sealed class RestockItemEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/inventory/stock/{productId:guid}/restock", async (
            Guid productId,
            Request request,
            ICommandHandler<RestockItemCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(
                new RestockItemCommand(productId, request.Quantity, request.Reference ?? string.Empty),
                cancellationToken);

            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyInventory)
        .WithTags(Tags.Inventory);
    }

    internal sealed record Request(int Quantity, string? Reference);
}

internal sealed class AdjustStockEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPut("api/inventory/stock/{productId:guid}/adjust", async (
            Guid productId,
            Request request,
            ICommandHandler<AdjustStockCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(
                new AdjustStockCommand(productId, request.QuantityDelta, request.ReorderThreshold, request.Reason),
                cancellationToken);

            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyInventory)
        .WithTags(Tags.Inventory);
    }

    internal sealed record Request(int QuantityDelta, int? ReorderThreshold, string Reason);
}

internal sealed class GetStockMovementsEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/inventory/movements", async (
            Guid? productId,
            int? limit,
            IQueryHandler<GetStockMovementsQuery, IReadOnlyCollection<StockMovementResponse>> handler,
            CancellationToken cancellationToken) =>
        {
            Result<IReadOnlyCollection<StockMovementResponse>> result =
                await handler.Handle(new GetStockMovementsQuery(productId, limit ?? 50), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ReadInventory)
        .WithTags(Tags.Inventory);
    }
}
