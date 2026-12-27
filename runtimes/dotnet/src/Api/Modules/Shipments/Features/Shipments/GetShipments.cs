using System.Data;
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

namespace ModularMonolith.Modules.Shipments.Features.Shipments;

public sealed record GetShipmentsQuery(
    string? Status = null,
    Guid? CustomerId = null,
    int Page = 1,
    int PageSize = Paging.DefaultPageSize,
    string? SearchTerm = null);

internal sealed class ShipmentHeadRow
{
    public const string SelectSql =
        """
        SELECT
            s.id, s.shipment_number, s.order_id, s.order_number, s.recipient_name, s.shipping_street,
            s.shipping_city, s.shipping_country, s.shipping_postal_code, s.status, s.carrier, s.tracking_code,
            s.created_at_utc, s.dispatched_at_utc, s.delivered_at_utc
        FROM shipments.shipments s
        """;

    public Guid Id { get; init; }
    public string ShipmentNumber { get; init; } = string.Empty;
    public Guid OrderId { get; init; }
    public string OrderNumber { get; init; } = string.Empty;
    public string RecipientName { get; init; } = string.Empty;
    public string ShippingStreet { get; init; } = string.Empty;
    public string ShippingCity { get; init; } = string.Empty;
    public string ShippingCountry { get; init; } = string.Empty;
    public string ShippingPostalCode { get; init; } = string.Empty;
    public string Status { get; init; } = string.Empty;
    public string? Carrier { get; init; }
    public string? TrackingCode { get; init; }
    public DateTime CreatedAtUtc { get; init; }
    public DateTime? DispatchedAtUtc { get; init; }
    public DateTime? DeliveredAtUtc { get; init; }

    public ShipmentResponse ToResponse(IReadOnlyCollection<ShipmentItemResponse> items) =>
        new(
            Id,
            ShipmentNumber,
            OrderId,
            OrderNumber,
            RecipientName,
            ShippingStreet,
            ShippingCity,
            ShippingCountry,
            ShippingPostalCode,
            Status,
            Carrier,
            TrackingCode,
            CreatedAtUtc,
            DispatchedAtUtc,
            DeliveredAtUtc,
            items);
}

public sealed record ShipmentItemResponse(
    Guid Id,
    Guid ProductId,
    string Sku,
    string ProductName,
    int Quantity);

public sealed record ShipmentResponse(
    Guid Id,
    string ShipmentNumber,
    Guid OrderId,
    string OrderNumber,
    string RecipientName,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    string Status,
    string? Carrier,
    string? TrackingCode,
    DateTime CreatedAtUtc,
    DateTime? DispatchedAtUtc,
    DateTime? DeliveredAtUtc,
    IReadOnlyCollection<ShipmentItemResponse> Items);

internal sealed class GetShipmentsQueryHandler(NpgsqlDataSource dataSource)
{
    public async Task<Result<PagedList<ShipmentResponse>>> Handle(
        GetShipmentsQuery query,
        CancellationToken cancellationToken = default)
    {
        (int page, int pageSize, long offset) = Paging.Normalize(query.Page, query.PageSize);

        string? status = string.IsNullOrWhiteSpace(query.Status) ? null : query.Status.Trim();
        string? searchPattern = string.IsNullOrWhiteSpace(query.SearchTerm)
            ? null
            : $"%{query.SearchTerm.Trim()}%";
        string where = SqlFilters.Where(
            status is null ? null : "s.status = @Status",
            query.CustomerId is null ? null : "s.customer_id = @CustomerId",
            searchPattern is null
                ? null
                : "(s.order_number || ' ' || s.shipment_number || ' ' || s.recipient_name) COLLATE pg_c_utf8 ILIKE @SearchPattern");

        using TableScans.Place? scan = searchPattern is not null && query.CustomerId is null
            ? await TableScans.StartAsync(cancellationToken)
            : null;
        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);
        await using DbTransaction transaction = await connection.BeginTransactionAsync(IsolationLevel.RepeatableRead, cancellationToken);

        var parameters = new
        {
            query.CustomerId,
            Status = status,
            SearchPattern = searchPattern,
            PageSize = pageSize,
            Offset = offset
        };

        int totalCount;
        ShipmentHeadRow[] heads;
        if (searchPattern is null)
        {
            await using SqlMapper.GridReader multi = await connection.QueryMultipleAsync(new CommandDefinition(
                Sql(where), parameters, transaction, cancellationToken: cancellationToken));
            totalCount = await multi.ReadSingleAsync<int>();
            heads = (await multi.ReadAsync<ShipmentHeadRow>()).ToArray();
        }
        else
        {
            FoundRow found = await connection.QuerySingleAsync<FoundRow>(new CommandDefinition(
                SearchSql(where), parameters, transaction, cancellationToken: cancellationToken));
            totalCount = found.TotalCount;
            heads = (await connection.QueryAsync<ShipmentHeadRow>(new CommandDefinition(
                HeadsSql("WHERE s.id = ANY(@Ids)"),
                new { found.Ids, PageSize = pageSize, Offset = 0 },
                transaction,
                cancellationToken: cancellationToken))).ToArray();
        }

        if (heads.Length == 0)
        {
            await transaction.CommitAsync(cancellationToken);
            return new PagedList<ShipmentResponse>([], page, pageSize, totalCount);
        }

        Guid[] shipmentIds = heads.Select(h => h.Id).ToArray();
        const string itemsSql =
            """
            SELECT
                si.shipment_id AS ShipmentId,
                si.id AS Id,
                si.product_id AS ProductId,
                si.sku AS Sku,
                si.product_name AS ProductName,
                si.quantity AS Quantity
            FROM shipments.shipment_items si
            WHERE si.shipment_id = ANY(@ShipmentIds)
            ORDER BY si.sku ASC
            """;

        IEnumerable<ShipmentItemWithParentRow> itemRows =
            await connection.QueryAsync<ShipmentItemWithParentRow>(
                new CommandDefinition(itemsSql, new { ShipmentIds = shipmentIds }, transaction, cancellationToken: cancellationToken));
        await transaction.CommitAsync(cancellationToken);

        ILookup<Guid, ShipmentItemResponse> itemsByShipment = itemRows.ToLookup(
            r => r.ShipmentId,
            r => new ShipmentItemResponse(r.Id, r.ProductId, r.Sku, r.ProductName, r.Quantity));

        ShipmentResponse[] result = heads
            .Select(h => h.ToResponse(itemsByShipment[h.Id].ToArray()))
            .ToArray();

        return new PagedList<ShipmentResponse>(result, page, pageSize, totalCount);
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
            SELECT COUNT(*)::int AS TotalCount, array_agg(s.id ORDER BY s.created_at_utc DESC, s.id DESC) AS Ids
            FROM shipments.shipments s
            {where}
        ) t
        """;

    private static string Sql(string where) =>
        $"""
        SELECT COUNT(*)::int
        FROM shipments.shipments s
        {where};

        {HeadsSql(where)}
        """;

    private static string HeadsSql(string where) =>
        $"""
        {ShipmentHeadRow.SelectSql}
        {where}
        ORDER BY s.created_at_utc DESC, s.id DESC
        LIMIT @PageSize OFFSET @Offset
        """;

    private sealed class FoundRow
    {
        public int TotalCount { get; init; }
        public Guid[] Ids { get; init; } = [];
    }

    private sealed class ShipmentItemWithParentRow
    {
        public Guid ShipmentId { get; init; }
        public Guid Id { get; init; }
        public Guid ProductId { get; init; }
        public string Sku { get; init; } = string.Empty;
        public string ProductName { get; init; } = string.Empty;
        public int Quantity { get; init; }
    }
}

internal static class GetShipmentsEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/shipments", async (
            ClaimsPrincipal claims,
            string? status,
            string? search,
            int? page,
            int? pageSize,
            GetShipmentsQueryHandler handler,
            CancellationToken cancellationToken) =>
        {
            if (!claims.TryGetCustomerScope(Permissions.ManageShipments, out Guid? customerId))
            {
                return Results.Unauthorized();
            }

            Result<PagedList<ShipmentResponse>> result = await handler.Handle(
                new GetShipmentsQuery(status, customerId, page ?? 1, pageSize ?? Paging.DefaultPageSize, search),
                cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ReadShipments)
        .WithTags(Tags.Shipments);
    }
}
