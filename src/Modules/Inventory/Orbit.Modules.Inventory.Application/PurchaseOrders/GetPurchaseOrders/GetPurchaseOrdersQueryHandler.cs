using System.Data.Common;
using Dapper;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;

namespace Orbit.Modules.Inventory.Application.PurchaseOrders.GetPurchaseOrders;

internal sealed class GetPurchaseOrdersQueryHandler(IDbConnectionFactory db)
    : IQueryHandler<GetPurchaseOrdersQuery, IReadOnlyCollection<PurchaseOrderResponse>>
{
    public async Task<Result<IReadOnlyCollection<PurchaseOrderResponse>>> Handle(
        GetPurchaseOrdersQuery query,
        CancellationToken cancellationToken = default)
    {
        const string sql = """
            SELECT p.id AS Id, p.product_id AS ProductId, s.sku AS Sku, s.product_name AS ProductName,
                   p.supplier AS Supplier, p.ordered_quantity AS OrderedQuantity, p.received_quantity AS ReceivedQuantity,
                   p.status AS Status, p.created_at_utc AS CreatedAtUtc, p.updated_at_utc AS UpdatedAtUtc
            FROM inventory.purchase_orders p
            JOIN inventory.stock_items s ON s.product_id = p.product_id
            ORDER BY p.created_at_utc DESC, p.id DESC
            """;

        await using DbConnection connection = await db.OpenConnectionAsync(cancellationToken);
        var rows = await connection.QueryAsync<PurchaseOrderResponse>(new CommandDefinition(sql, cancellationToken: cancellationToken));
        return Result.Success<IReadOnlyCollection<PurchaseOrderResponse>>(rows.AsList());
    }
}
