using System.Data.Common;
using Dapper;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;

namespace Orbit.Modules.Shipments.Application.Shipments.GetShipments;

internal sealed class GetShipmentsQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetShipmentsQuery, IReadOnlyCollection<ShipmentResponse>>
{
    public async Task<Result<IReadOnlyCollection<ShipmentResponse>>> Handle(
        GetShipmentsQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                s.id AS Id,
                s.shipment_number AS ShipmentNumber,
                s.order_id AS OrderId,
                s.order_number AS OrderNumber,
                s.recipient_name AS RecipientName,
                s.shipping_street AS ShippingStreet,
                s.shipping_city AS ShippingCity,
                s.shipping_country AS ShippingCountry,
                s.shipping_postal_code AS ShippingPostalCode,
                s.status AS Status,
                s.carrier AS Carrier,
                s.tracking_code AS TrackingCode,
                s.created_at_utc AS CreatedAtUtc,
                s.dispatched_at_utc AS DispatchedAtUtc,
                s.delivered_at_utc AS DeliveredAtUtc
            FROM shipments.shipments s
            WHERE (@Status IS NULL OR s.status = @Status) AND (@CustomerId IS NULL OR s.customer_id = @CustomerId)
            ORDER BY s.created_at_utc DESC
            LIMIT 100
            """;

        ShipmentHeadRow[] heads = (await connection.QueryAsync<ShipmentHeadRow>(
            sql,
            new { query.CustomerId, Status = string.IsNullOrWhiteSpace(query.Status) ? null : query.Status.Trim() })).ToArray();

        if (heads.Length == 0)
        {
            return Result.Success<IReadOnlyCollection<ShipmentResponse>>([]);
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
            await connection.QueryAsync<ShipmentItemWithParentRow>(itemsSql, new { ShipmentIds = shipmentIds });

        ILookup<Guid, ShipmentItemResponse> itemsByShipment = itemRows.ToLookup(
            r => r.ShipmentId,
            r => new ShipmentItemResponse(r.Id, r.ProductId, r.Sku, r.ProductName, r.Quantity));

        ShipmentResponse[] result = heads
            .Select(h => h.ToResponse(itemsByShipment[h.Id].ToArray()))
            .ToArray();

        return Result.Success<IReadOnlyCollection<ShipmentResponse>>(result);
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
