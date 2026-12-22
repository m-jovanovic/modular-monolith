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

        CurrencyRow[] currencies =
        [
            .. await connection.QueryAsync<CurrencyRow>(new CommandDefinition(
                Sql(SqlFilters.Where(customerFilter)), query, cancellationToken: cancellationToken))
        ];

        return new OrdersOverviewResponse(
            currencies.Sum(c => c.TotalOrders),
            currencies.Sum(c => c.PendingStockCount),
            currencies.Sum(c => c.ConfirmedCount),
            currencies.Sum(c => c.ShippedCount),
            currencies.Sum(c => c.DeliveredCount),
            currencies.Sum(c => c.RejectedOrCancelledCount),
            [.. currencies
                .Where(c => c.ConfirmedRevenue is not null)
                .Select(c => new CurrencyAmountResponse(c.Currency, c.ConfirmedRevenue!.Value))]);
    }

    /// <summary>One row per currency, so the counts and the revenue come out of one pass over the orders.</summary>
    private static string Sql(string where) =>
        $"""
        SELECT
            currency AS Currency,
            COUNT(*)::int AS TotalOrders,
            COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS PendingStockCount,
            COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS ConfirmedCount,
            COUNT(*) FILTER (WHERE status = 'Shipped')::int AS ShippedCount,
            COUNT(*) FILTER (WHERE status = 'Delivered')::int AS DeliveredCount,
            COUNT(*) FILTER (WHERE status IN ('StockRejected', 'CancellationPending', 'Cancelled'))::int AS RejectedOrCancelledCount,
            SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')) AS ConfirmedRevenue
        FROM orders.orders
        {where}
        GROUP BY currency
        ORDER BY currency
        """;

    private sealed record CurrencyRow(
        string Currency,
        int TotalOrders,
        int PendingStockCount,
        int ConfirmedCount,
        int ShippedCount,
        int DeliveredCount,
        int RejectedOrCancelledCount,
        decimal? ConfirmedRevenue);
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
