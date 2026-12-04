using System.Data.Common;
using Dapper;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Shipments.Application.Shipments.GetShipments;
using Orbit.Modules.Shipments.Domain.Shipments;

namespace Orbit.Modules.Shipments.Application.Shipments.GetShipmentById;

internal sealed class GetShipmentByIdQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetShipmentByIdQuery, ShipmentResponse>
{
    public async Task<Result<ShipmentResponse>> Handle(
        GetShipmentByIdQuery query,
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
            WHERE s.id = @ShipmentId AND (@CustomerId IS NULL OR s.customer_id = @CustomerId);

            SELECT
                si.id AS Id,
                si.product_id AS ProductId,
                si.sku AS Sku,
                si.product_name AS ProductName,
                si.quantity AS Quantity
            FROM shipments.shipment_items si
            WHERE si.shipment_id = @ShipmentId
            ORDER BY si.sku ASC;
            """;

        await using SqlMapper.GridReader multi = await connection.QueryMultipleAsync(sql, query);
        ShipmentHeadRow? head = await multi.ReadSingleOrDefaultAsync<ShipmentHeadRow>();

        if (head is null)
        {
            return Result.Failure<ShipmentResponse>(ShipmentErrors.NotFound(query.ShipmentId));
        }

        ShipmentItemResponse[] items = (await multi.ReadAsync<ShipmentItemResponse>()).ToArray();
        return head.ToResponse(items);
    }
}
