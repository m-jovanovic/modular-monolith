using System.Data.Common;
using System.Security.Claims;
using Dapper;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using ModularMonolith.Common.Database;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using Npgsql;

namespace ModularMonolith.Modules.Orders.Features.Orders;

public sealed record GetOrdersOverviewQuery(Guid? CustomerId = null);

/// <summary>Revenue is reported per currency: amounts in different currencies are never added together.</summary>
public sealed record OrdersOverviewResponse(
    int TotalOrders,
    int PendingStockCount,
    int ConfirmedCount,
    int ShippedCount,
    int DeliveredCount,
    int RejectedOrCancelledCount,
    IReadOnlyList<CurrencyAmountResponse> ConfirmedRevenueByCurrency);

public sealed record CurrencyAmountResponse(string Currency, decimal Amount);

internal sealed class GetOrdersOverviewQueryHandler(NpgsqlDataSource dataSource)
{
    public async Task<Result<OrdersOverviewResponse>> Handle(
        GetOrdersOverviewQuery query,
        CancellationToken cancellationToken = default)
    {
        string? customerFilter = query.CustomerId is null ? null : "customer_id = @CustomerId";

        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);

        await using SqlMapper.GridReader grid = await connection.QueryMultipleAsync(
            new CommandDefinition(Sql(customerFilter), query, cancellationToken: cancellationToken));
        StatusCounts counts = await grid.ReadSingleAsync<StatusCounts>();
        CurrencyAmountResponse[] revenue = [.. await grid.ReadAsync<CurrencyAmountResponse>()];

        return new OrdersOverviewResponse(
            counts.TotalOrders,
            counts.PendingStockCount,
            counts.ConfirmedCount,
            counts.ShippedCount,
            counts.DeliveredCount,
            counts.RejectedOrCancelledCount,
            revenue);
    }

    private static string Sql(string? customerFilter) =>
        $"""
        SELECT
            COUNT(*)::int AS TotalOrders,
            COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS PendingStockCount,
            COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS ConfirmedCount,
            COUNT(*) FILTER (WHERE status = 'Shipped')::int AS ShippedCount,
            COUNT(*) FILTER (WHERE status = 'Delivered')::int AS DeliveredCount,
            COUNT(*) FILTER (WHERE status IN ('StockRejected', 'CancellationPending', 'Cancelled'))::int AS RejectedOrCancelledCount
        FROM orders.orders
        {SqlFilters.Where(customerFilter)};

        SELECT currency AS Currency, SUM(total_amount) AS Amount
        FROM orders.orders
        {SqlFilters.Where(customerFilter, "status IN ('Confirmed', 'Shipped', 'Delivered')")}
        GROUP BY currency
        ORDER BY currency;
        """;

    private sealed record StatusCounts(
        int TotalOrders,
        int PendingStockCount,
        int ConfirmedCount,
        int ShippedCount,
        int DeliveredCount,
        int RejectedOrCancelledCount);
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
