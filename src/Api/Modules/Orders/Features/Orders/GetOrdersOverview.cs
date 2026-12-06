using System.Data.Common;
using System.Security.Claims;
using Dapper;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Npgsql;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;

namespace ModularMonolith.Modules.Orders.Features.Orders;

public sealed record GetOrdersOverviewQuery(Guid? CustomerId = null);

public sealed record OrdersOverviewResponse(
    int TotalOrders,
    int PendingStockCount,
    int ConfirmedCount,
    int ShippedCount,
    int DeliveredCount,
    int RejectedOrCancelledCount,
    decimal ConfirmedRevenue);

internal sealed class GetOrdersOverviewQueryHandler(NpgsqlDataSource dataSource)
{
    public async Task<Result<OrdersOverviewResponse>> Handle(
        GetOrdersOverviewQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                COUNT(*)::int AS TotalOrders,
                COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS PendingStockCount,
                COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS ConfirmedCount,
                COUNT(*) FILTER (WHERE status = 'Shipped')::int AS ShippedCount,
                COUNT(*) FILTER (WHERE status = 'Delivered')::int AS DeliveredCount,
                COUNT(*) FILTER (WHERE status IN ('StockRejected', 'Cancelled'))::int AS RejectedOrCancelledCount,
                COALESCE(SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')), 0) AS ConfirmedRevenue
            FROM orders.orders
            WHERE (@CustomerId IS NULL OR customer_id = @CustomerId)
            """;

        OrdersOverviewResponse summary = await connection.QuerySingleAsync<OrdersOverviewResponse>(sql, query);
        return summary;
    }
}

internal static class GetOrdersOverviewEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/orders/overview", async (
            ClaimsPrincipal claims,
            GetOrdersOverviewQueryHandler handler,
            CancellationToken cancellationToken) =>
        {
            if (!claims.TryGetCustomerScope(Permissions.ManageOrders, out Guid? customerId))
            {
                return Results.Unauthorized();
            }

            Result<OrdersOverviewResponse> result =
                await handler.Handle(new GetOrdersOverviewQuery(customerId), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ReadOrders)
        .WithTags(Tags.Orders);
    }
}
