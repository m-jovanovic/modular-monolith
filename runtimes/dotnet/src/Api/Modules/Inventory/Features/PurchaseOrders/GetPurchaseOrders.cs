using System.Data;
using System.Data.Common;
using Dapper;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using ModularMonolith.Common;
using ModularMonolith.Common.Database;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using Npgsql;

namespace ModularMonolith.Modules.Inventory.Features.PurchaseOrders;

public sealed record GetPurchaseOrdersQuery(
    int Page = 1,
    int PageSize = Paging.DefaultPageSize,
    string? SearchTerm = null,
    string? Status = null);

public sealed record PurchaseOrderResponse(
    Guid Id,
    Guid ProductId,
    string Sku,
    string ProductName,
    string Supplier,
    int OrderedQuantity,
    int ReceivedQuantity,
    string Status,
    DateTime CreatedAtUtc,
    DateTime UpdatedAtUtc);

internal sealed class GetPurchaseOrdersQueryHandler(NpgsqlDataSource db)
{
    public async Task<Result<PagedList<PurchaseOrderResponse>>> Handle(
        GetPurchaseOrdersQuery query,
        CancellationToken cancellationToken = default)
    {
        (int page, int pageSize, long offset) = Paging.Normalize(query.Page, query.PageSize);
        string? searchPattern = string.IsNullOrWhiteSpace(query.SearchTerm)
            ? null
            : $"%{query.SearchTerm.Trim()}%";

        string? status = string.IsNullOrWhiteSpace(query.Status) ? null : query.Status.Trim();
        string where = SqlFilters.Where(
            status switch
            {
                null => null,
                "Outstanding" => "p.status IN ('Open', 'PartiallyReceived')",
                _ => "p.status = @Status"
            },
            searchPattern is null ? null : SearchFilter);

        await using DbConnection connection = await db.OpenConnectionAsync(cancellationToken);
        await using DbTransaction transaction = await connection.BeginTransactionAsync(IsolationLevel.RepeatableRead, cancellationToken);
        await using SqlMapper.GridReader multi = await connection.QueryMultipleAsync(
            new CommandDefinition(
                Sql(where, searching: searchPattern is not null),
                new { Status = status, SearchPattern = searchPattern, PageSize = pageSize, Offset = offset },
                transaction,
                cancellationToken: cancellationToken));
        int totalCount = await multi.ReadSingleAsync<int>();
        PurchaseOrderResponse[] rows = (await multi.ReadAsync<PurchaseOrderResponse>()).ToArray();
        await transaction.CommitAsync(cancellationToken);
        return new PagedList<PurchaseOrderResponse>(rows, page, pageSize, totalCount);
    }

    /// <summary>Match the console label and its original PO- prefix.</summary>
    private const string SearchFilter =
        "(s.sku || ' ' || p.supplier || ' ' || s.product_name || ' PO-' || left(p.id::text, 8) || '-' || right(p.id::text, 8)) COLLATE pg_c_utf8 ILIKE @SearchPattern";

    private const string JoinStock = "JOIN inventory.stock_items s ON s.product_id = p.product_id";

    private static string Sql(string where, bool searching) =>
        $"""
        SELECT COUNT(*)::int
        FROM inventory.purchase_orders p
        {(searching ? JoinStock : string.Empty)}
        {where};

        SELECT p.id AS Id, p.product_id AS ProductId, s.sku AS Sku, s.product_name AS ProductName,
               p.supplier AS Supplier, p.ordered_quantity AS OrderedQuantity, p.received_quantity AS ReceivedQuantity,
               p.status AS Status, p.created_at_utc AS CreatedAtUtc, p.updated_at_utc AS UpdatedAtUtc
        FROM inventory.purchase_orders p
        {JoinStock}
        {where}
        ORDER BY p.created_at_utc DESC, p.id DESC
        LIMIT @PageSize OFFSET @Offset
        """;
}

internal static class GetPurchaseOrdersEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/inventory/purchase-orders", async (
            string? status,
            string? search,
            int? page,
            int? pageSize,
            GetPurchaseOrdersQueryHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result<PagedList<PurchaseOrderResponse>> result = await handler.Handle(
                new GetPurchaseOrdersQuery(page ?? 1, pageSize ?? Paging.DefaultPageSize, search, status), cancellationToken);
            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyInventory)
        .WithTags(Tags.Inventory);
    }
}
