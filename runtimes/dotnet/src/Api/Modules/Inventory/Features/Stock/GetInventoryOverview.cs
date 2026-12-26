using System.Data.Common;
using System.Security.Claims;
using Dapper;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using ModularMonolith.Common.Auth;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using Npgsql;

namespace ModularMonolith.Modules.Inventory.Features.Stock;

public sealed record GetInventoryOverviewQuery(bool IncludePurchaseOrders);

/// <summary>The purchase order numbers are null for a caller who may not read purchase orders.</summary>
public sealed record InventoryOverviewResponse(
    long QuantityOnHand,
    long QuantityReserved,
    long AvailableQuantity,
    int? OutstandingPurchaseOrderCount,
    long? QuantityOnOrder);

internal sealed class GetInventoryOverviewQueryHandler(NpgsqlDataSource dataSource)
{
    public async Task<Result<InventoryOverviewResponse>> Handle(
        GetInventoryOverviewQuery query,
        CancellationToken cancellationToken = default)
    {
        const string sql =
            """
            SELECT
                s.on_hand AS QuantityOnHand,
                s.reserved AS QuantityReserved,
                s.on_hand - s.reserved AS AvailableQuantity,
                p.outstanding AS OutstandingPurchaseOrderCount,
                p.on_order AS QuantityOnOrder
            FROM (
                SELECT
                    COALESCE(SUM(quantity_on_hand), 0)::bigint AS on_hand,
                    COALESCE(SUM(quantity_reserved), 0)::bigint AS reserved
                FROM inventory.stock_items
            ) s
            LEFT JOIN (
                SELECT
                    COUNT(*)::int AS outstanding,
                    COALESCE(SUM(ordered_quantity - received_quantity), 0)::bigint AS on_order
                FROM inventory.purchase_orders
                WHERE status IN ('Open', 'PartiallyReceived')
            ) p ON @IncludePurchaseOrders
            """;

        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);

        return await connection.QuerySingleAsync<InventoryOverviewResponse>(
            new CommandDefinition(sql, query, cancellationToken: cancellationToken));
    }
}

internal static class GetInventoryOverviewEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/inventory/overview", async (
            ClaimsPrincipal claims,
            GetInventoryOverviewQueryHandler handler,
            CancellationToken cancellationToken) =>
        {
            // Stock is public, purchase orders are not: the same rules as their lists.
            bool includePurchaseOrders = claims.HasClaim(CustomClaims.Permission, Permissions.ModifyInventory);

            Result<InventoryOverviewResponse> result =
                await handler.Handle(new GetInventoryOverviewQuery(includePurchaseOrders), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .AllowAnonymous()
        .WithTags(Tags.Inventory);
    }
}
