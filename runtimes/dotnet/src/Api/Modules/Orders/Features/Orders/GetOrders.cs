using System.Data.Common;
using System.Security.Claims;
using Dapper;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using ModularMonolith.Common;
using ModularMonolith.Common.Database;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using Npgsql;

namespace ModularMonolith.Modules.Orders.Features.Orders;

public sealed record GetOrdersQuery(
    Guid? CustomerId,
    string? Status,
    int Page = 1,
    int PageSize = 25,
    string? SearchTerm = null);

internal sealed class GetOrdersQueryHandler(NpgsqlDataSource dataSource)
{
    public async Task<Result<PagedList<OrderResponse>>> Handle(
        GetOrdersQuery query,
        CancellationToken cancellationToken = default)
    {
        (int page, int pageSize, long offset) = Paging.Normalize(query.Page, query.PageSize);

        string? status = string.IsNullOrWhiteSpace(query.Status) ? null : query.Status.Trim();
        string? searchPattern = string.IsNullOrWhiteSpace(query.SearchTerm)
            ? null
            : $"%{query.SearchTerm.Trim()}%";
        string where = SqlFilters.Where(
            query.CustomerId is null ? null : "o.customer_id = @CustomerId",
            status is null ? null : "o.status = @Status",
            searchPattern is null
                ? null
                : "(o.order_number || ' ' || o.customer_name || ' ' || o.customer_email) COLLATE pg_c_utf8 ILIKE @SearchPattern");

        using TableScans.Place? scan = searchPattern is not null && query.CustomerId is null
            ? await TableScans.StartAsync(cancellationToken)
            : null;
        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);

        var parameters = new
        {
            query.CustomerId,
            Status = status,
            SearchPattern = searchPattern,
            PageSize = pageSize,
            Offset = offset
        };

        int totalCount;
        OrderHeadRow[] heads;
        if (searchPattern is null)
        {
            await using SqlMapper.GridReader multi = await connection.QueryMultipleAsync(new CommandDefinition(
                Sql(where), parameters, cancellationToken: cancellationToken));
            totalCount = await multi.ReadSingleAsync<int>();
            heads = (await multi.ReadAsync<OrderHeadRow>()).ToArray();
        }
        else
        {
            FoundRow found = await connection.QuerySingleAsync<FoundRow>(new CommandDefinition(
                SearchSql(where), parameters, cancellationToken: cancellationToken));
            totalCount = found.TotalCount;
            heads = (await connection.QueryAsync<OrderHeadRow>(new CommandDefinition(
                HeadsSql("WHERE o.id = ANY(@Ids)"),
                new { found.Ids, PageSize = pageSize, Offset = 0 },
                cancellationToken: cancellationToken))).ToArray();
        }

        if (heads.Length == 0)
        {
            return new PagedList<OrderResponse>([], page, pageSize, totalCount);
        }

        Guid[] orderIds = heads.Select(h => h.Id).ToArray();
        const string itemsSql =
            """
            SELECT
                oi.order_id AS OrderId,
                oi.id AS Id,
                oi.product_id AS ProductId,
                oi.sku AS Sku,
                oi.product_name AS ProductName,
                oi.quantity AS Quantity,
                oi.unit_price AS UnitPrice,
                oi.line_total AS LineTotal
            FROM orders.order_items oi
            WHERE oi.order_id = ANY(@OrderIds)
            ORDER BY oi.sku ASC
            """;

        IEnumerable<OrderItemWithParentRow> itemRows =
            await connection.QueryAsync<OrderItemWithParentRow>(
                new CommandDefinition(itemsSql, new { OrderIds = orderIds }, cancellationToken: cancellationToken));

        ILookup<Guid, OrderItemResponse> itemsByOrder = itemRows.ToLookup(
            r => r.OrderId,
            r => new OrderItemResponse(r.Id, r.ProductId, r.Sku, r.ProductName, r.Quantity, r.UnitPrice, r.LineTotal));

        OrderResponse[] responses = heads
            .Select(h => h.ToResponse(itemsByOrder[h.Id].ToArray()))
            .ToArray();

        return new PagedList<OrderResponse>(responses, page, pageSize, totalCount);
    }

    /// <summary>
    /// No index serves a search, so it reads every row that the other filters leave. It does that once, for the
    /// count and the page together. A page query of its own would walk the rows newest first until the page is
    /// full, which is much slower than a parallel scan when few rows match.
    /// </summary>
    private static string SearchSql(string where) =>
        $"""
        SELECT t.TotalCount, ARRAY(SELECT unnest(t.Ids) LIMIT @PageSize OFFSET @Offset) AS Ids
        FROM (
            SELECT COUNT(*)::int AS TotalCount, array_agg(o.id ORDER BY o.created_at_utc DESC, o.id DESC) AS Ids
            FROM orders.orders o
            {where}
        ) t
        """;

    private static string Sql(string where) =>
        $"""
        SELECT COUNT(*)::int
        FROM orders.orders o
        {where};

        {HeadsSql(where)}
        """;

    private static string HeadsSql(string where) =>
        $"""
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
        {where}
        ORDER BY o.created_at_utc DESC, o.id DESC
        LIMIT @PageSize OFFSET @Offset;
        """;

    private sealed class FoundRow
    {
        public int TotalCount { get; init; }
        public Guid[] Ids { get; init; } = [];
    }

    private sealed class OrderItemWithParentRow
    {
        public Guid OrderId { get; init; }
        public Guid Id { get; init; }
        public Guid ProductId { get; init; }
        public string Sku { get; init; } = string.Empty;
        public string ProductName { get; init; } = string.Empty;
        public int Quantity { get; init; }
        public decimal UnitPrice { get; init; }
        public decimal LineTotal { get; init; }
    }
}

internal static class GetOrdersEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/orders", async (
            ClaimsPrincipal claims,
            bool? mineOnly,
            string? status,
            string? search,
            int? page,
            int? pageSize,
            GetOrdersQueryHandler handler,
            CancellationToken cancellationToken) =>
        {
            if (!claims.TryGetCustomerScope(Permissions.ManageOrders, out Guid? filterCustomerId, mineOnly == true))
            {
                return Results.Unauthorized();
            }

            Result<PagedList<OrderResponse>> result = await handler.Handle(
                new GetOrdersQuery(filterCustomerId, status, page ?? 1, pageSize ?? 25, search),
                cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ReadOrders)
        .WithTags(Tags.Orders);
    }
}
