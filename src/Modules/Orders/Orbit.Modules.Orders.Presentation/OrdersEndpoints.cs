using System.Reflection;
using System.Security.Claims;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Application.Paging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Orders.Application;

namespace Orbit.Modules.Orders.Presentation;

public static class AssemblyReference
{
    public static readonly Assembly Assembly = typeof(AssemblyReference).Assembly;
}

internal static class Tags
{
    internal const string Orders = "Orders";
}

internal static class Permissions
{
    internal const string ReadOrders = "orders:read";
    internal const string CreateOrders = "orders:create";
    internal const string ManageOrders = "orders:manage";
}

internal sealed class PlaceOrderEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/orders", async (
            ClaimsPrincipal claims,
            Request request,
            ICommandHandler<PlaceOrderCommand, Guid> handler,
            CancellationToken cancellationToken) =>
        {
            string? sub = claims.FindFirstValue("orbit_uid")
                ?? claims.FindFirstValue("sub")
                ?? claims.FindFirstValue(ClaimTypes.NameIdentifier);
            if (!Guid.TryParse(sub, out Guid customerId))
            {
                return Results.Unauthorized();
            }

            string? email = claims.FindFirstValue("email") ?? claims.FindFirstValue(ClaimTypes.Email);

            PlaceOrderLineRequest[] lines = request.Items
                .Select(i => new PlaceOrderLineRequest(i.ProductId, i.Quantity))
                .ToArray();

            Result<Guid> result = await handler.Handle(
                new PlaceOrderCommand(
                    customerId,
                    email,
                    request.RecipientName,
                    request.ShippingStreet,
                    request.ShippingCity,
                    request.ShippingCountry,
                    request.ShippingPostalCode,
                    lines),
                cancellationToken);

            return result.Match(
                orderId => Results.Created($"/api/orders/{orderId}", new { orderId }),
                ApiResults.Problem);
        })
        .RequirePermission(Permissions.CreateOrders)
        .WithTags(Tags.Orders);
    }

    internal sealed record OrderLineItemInput(Guid ProductId, int Quantity);

    internal sealed record Request(
        string? RecipientName,
        string ShippingStreet,
        string ShippingCity,
        string ShippingCountry,
        string ShippingPostalCode,
        IReadOnlyCollection<OrderLineItemInput> Items);
}

internal sealed class GetOrdersEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/orders", async (
            ClaimsPrincipal claims,
            bool? mineOnly,
            string? status,
            int? page,
            int? pageSize,
            IQueryHandler<GetOrdersQuery, PagedList<OrderResponse>> handler,
            CancellationToken cancellationToken) =>
        {
            Guid? filterCustomerId = null;
            bool canManageAll = claims.FindAll("permission")
                .Any(c => string.Equals(c.Value, Permissions.ManageOrders, StringComparison.Ordinal));

            if (mineOnly == true || !canManageAll)
            {
                string? sub = claims.FindFirstValue("orbit_uid")
                ?? claims.FindFirstValue("sub")
                ?? claims.FindFirstValue(ClaimTypes.NameIdentifier);
                if (!Guid.TryParse(sub, out Guid parsedId))
                {
                    return Results.Unauthorized();
                }

                filterCustomerId = parsedId;
            }

            Result<PagedList<OrderResponse>> result = await handler.Handle(
                new GetOrdersQuery(filterCustomerId, status, page ?? 1, pageSize ?? 25),
                cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ReadOrders)
        .WithTags(Tags.Orders);
    }
}

internal sealed class GetOrderByIdEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/orders/{id:guid}", async (
            Guid id,
            IQueryHandler<GetOrderByIdQuery, OrderResponse> handler,
            CancellationToken cancellationToken) =>
        {
            Result<OrderResponse> result = await handler.Handle(new GetOrderByIdQuery(id), cancellationToken);
            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ReadOrders)
        .WithTags(Tags.Orders);
    }
}

internal sealed class GetOrdersOverviewEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/orders/overview", async (
            IQueryHandler<GetOrdersOverviewQuery, OrdersOverviewResponse> handler,
            CancellationToken cancellationToken) =>
        {
            Result<OrdersOverviewResponse> result =
                await handler.Handle(new GetOrdersOverviewQuery(), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ReadOrders)
        .WithTags(Tags.Orders);
    }
}

internal sealed class CancelOrderEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/orders/{id:guid}/cancel", async (
            Guid id,
            Request? request,
            ICommandHandler<CancelOrderCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(
                new CancelOrderCommand(id, request?.Reason ?? "Cancelled via API"),
                cancellationToken);

            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.CreateOrders)
        .WithTags(Tags.Orders);
    }

    internal sealed record Request(string? Reason);
}
