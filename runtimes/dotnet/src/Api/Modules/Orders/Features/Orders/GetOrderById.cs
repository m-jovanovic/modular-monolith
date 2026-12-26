using System.Data.Common;
using System.Security.Claims;
using Dapper;
using ModularMonolith.Common.Database;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using ModularMonolith.Modules.Orders.Domain.Orders;
using Npgsql;

namespace ModularMonolith.Modules.Orders.Features.Orders;

public sealed record GetOrderByIdQuery(Guid OrderId, Guid? CustomerId = null);

internal sealed class OrderHeadRow
{
    public const string SelectSql =
        """
        SELECT
            o.id, o.order_number, o.customer_id, o.customer_name, o.customer_email, o.shipping_street,
            o.shipping_city, o.shipping_country, o.shipping_postal_code, o.currency, o.total_amount, o.status,
            o.carrier, o.tracking_code, o.rejection_reason, o.cancellation_reason, o.created_at_utc,
            o.updated_at_utc
        FROM orders.orders o
        """;

    public Guid Id { get; init; }
    public string OrderNumber { get; init; } = string.Empty;
    public Guid CustomerId { get; init; }
    public string CustomerName { get; init; } = string.Empty;
    public string CustomerEmail { get; init; } = string.Empty;
    public string ShippingStreet { get; init; } = string.Empty;
    public string ShippingCity { get; init; } = string.Empty;
    public string ShippingCountry { get; init; } = string.Empty;
    public string ShippingPostalCode { get; init; } = string.Empty;
    public string Currency { get; init; } = "USD";
    public decimal TotalAmount { get; init; }
    public string Status { get; init; } = string.Empty;
    public string? Carrier { get; init; }
    public string? TrackingCode { get; init; }
    public string? RejectionReason { get; init; }
    public string? CancellationReason { get; init; }
    public DateTime CreatedAtUtc { get; init; }
    public DateTime UpdatedAtUtc { get; init; }

    public OrderResponse ToResponse(IReadOnlyCollection<OrderItemResponse> items) =>
        new(
            Id,
            OrderNumber,
            CustomerId,
            CustomerName,
            CustomerEmail,
            ShippingStreet,
            ShippingCity,
            ShippingCountry,
            ShippingPostalCode,
            Currency,
            TotalAmount,
            Status,
            Carrier,
            TrackingCode,
            RejectionReason,
            CancellationReason,
            CreatedAtUtc,
            UpdatedAtUtc,
            items);
}

public sealed record OrderItemResponse(
    Guid Id,
    Guid ProductId,
    string Sku,
    string ProductName,
    int Quantity,
    decimal UnitPrice,
    decimal LineTotal);

public sealed record OrderResponse(
    Guid Id,
    string OrderNumber,
    Guid CustomerId,
    string CustomerName,
    string CustomerEmail,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    string Currency,
    decimal TotalAmount,
    string Status,
    string? Carrier,
    string? TrackingCode,
    string? RejectionReason,
    string? CancellationReason,
    DateTime CreatedAtUtc,
    DateTime UpdatedAtUtc,
    IReadOnlyCollection<OrderItemResponse> Items);

internal sealed class GetOrderByIdQueryHandler(NpgsqlDataSource dataSource)
{
    public async Task<Result<OrderResponse>> Handle(
        GetOrderByIdQuery query,
        CancellationToken cancellationToken = default)
    {
        string where = SqlFilters.Where(
            "o.id = @OrderId",
            query.CustomerId is null ? null : "o.customer_id = @CustomerId");

        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);

        await using SqlMapper.GridReader multi = await connection.QueryMultipleAsync(
            new CommandDefinition(Sql(where), query, cancellationToken: cancellationToken));
        OrderHeadRow? head = await multi.ReadSingleOrDefaultAsync<OrderHeadRow>();
        if (head is null)
        {
            return Result.Failure<OrderResponse>(OrderErrors.NotFound(query.OrderId));
        }

        OrderItemResponse[] items = (await multi.ReadAsync<OrderItemResponse>()).ToArray();
        return head.ToResponse(items);
    }

    private static string Sql(string where) =>
        $"""
        {OrderHeadRow.SelectSql}
        {where};

        SELECT
            oi.id, oi.product_id, oi.sku, oi.product_name, oi.quantity, oi.unit_price, oi.line_total
        FROM orders.order_items oi
        JOIN orders.orders o ON o.id = oi.order_id
        {where}
        ORDER BY oi.sku ASC;
        """;
}

internal static class GetOrderByIdEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/orders/{id:guid}", async (
            ClaimsPrincipal claims,
            Guid id,
            GetOrderByIdQueryHandler handler,
            CancellationToken cancellationToken) =>
        {
            if (!claims.TryGetCustomerScope(Permissions.ManageOrders, out Guid? customerId))
            {
                return Results.Unauthorized();
            }

            Result<OrderResponse> result = await handler.Handle(new GetOrderByIdQuery(id, customerId), cancellationToken);
            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ReadOrders)
        .WithTags(Tags.Orders);
    }
}
