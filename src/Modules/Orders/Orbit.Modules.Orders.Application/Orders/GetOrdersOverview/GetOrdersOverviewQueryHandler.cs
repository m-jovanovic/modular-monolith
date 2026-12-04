using System.Data.Common;
using Dapper;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;

namespace Orbit.Modules.Orders.Application.Orders.GetOrdersOverview;

internal sealed class GetOrdersOverviewQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetOrdersOverviewQuery, OrdersOverviewResponse>
{
    public async Task<Result<OrdersOverviewResponse>> Handle(
        GetOrdersOverviewQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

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
