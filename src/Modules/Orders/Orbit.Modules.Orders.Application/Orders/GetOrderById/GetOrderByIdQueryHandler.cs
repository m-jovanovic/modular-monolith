using System.Data.Common;
using Dapper;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Orders.Domain.Orders;

namespace Orbit.Modules.Orders.Application.Orders.GetOrderById;

internal sealed class GetOrderByIdQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetOrderByIdQuery, OrderResponse>
{
    public async Task<Result<OrderResponse>> Handle(
        GetOrderByIdQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                o.id AS Id,
                o.order_number AS OrderNumber,
                o.customer_id AS CustomerId,
                o.customer_name AS CustomerName,
                o.customer_email AS CustomerEmail,
                o.shipping_street AS ShippingStreet,
                o.shipping_city AS ShippingCity,
                o.shipping_country AS ShippingCountry,
                o.shipping_postal_code AS ShippingPostalCode,
                o.currency AS Currency,
                o.total_amount AS TotalAmount,
                o.status AS Status,
                o.carrier AS Carrier,
                o.tracking_code AS TrackingCode,
                o.rejection_reason AS RejectionReason,
                o.cancellation_reason AS CancellationReason,
                o.created_at_utc AS CreatedAtUtc,
                o.updated_at_utc AS UpdatedAtUtc
            FROM orders.orders o
            WHERE o.id = @OrderId AND (@CustomerId IS NULL OR o.customer_id = @CustomerId);

            SELECT
                oi.id AS Id,
                oi.product_id AS ProductId,
                oi.sku AS Sku,
                oi.product_name AS ProductName,
                oi.quantity AS Quantity,
                oi.unit_price AS UnitPrice,
                oi.line_total AS LineTotal
            FROM orders.order_items oi
            WHERE oi.order_id = @OrderId
            ORDER BY oi.sku ASC;
            """;

        await using SqlMapper.GridReader multi = await connection.QueryMultipleAsync(sql, query);
        OrderHeadRow? head = await multi.ReadSingleOrDefaultAsync<OrderHeadRow>();
        if (head is null)
        {
            return Result.Failure<OrderResponse>(OrderErrors.NotFound(query.OrderId));
        }

        OrderItemResponse[] items = (await multi.ReadAsync<OrderItemResponse>()).ToArray();
        return head.ToResponse(items);
    }
}
