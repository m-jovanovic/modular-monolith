using System.Data.Common;
using System.Security.Claims;
using Dapper;
using ModularMonolith.Common.Database;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using ModularMonolith.Modules.Shipments.Domain.Shipments;
using Npgsql;

namespace ModularMonolith.Modules.Shipments.Features.Shipments;

public sealed record GetShipmentByIdQuery(Guid ShipmentId, Guid? CustomerId = null);

internal sealed class GetShipmentByIdQueryHandler(NpgsqlDataSource dataSource)
{
    public async Task<Result<ShipmentResponse>> Handle(
        GetShipmentByIdQuery query,
        CancellationToken cancellationToken = default)
    {
        string where = SqlFilters.Where(
            "s.id = @ShipmentId",
            query.CustomerId is null ? null : "s.customer_id = @CustomerId");

        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);

        await using SqlMapper.GridReader multi = await connection.QueryMultipleAsync(
            new CommandDefinition(Sql(where), query, cancellationToken: cancellationToken));
        ShipmentHeadRow? head = await multi.ReadSingleOrDefaultAsync<ShipmentHeadRow>();

        if (head is null)
        {
            return Result.Failure<ShipmentResponse>(ShipmentErrors.NotFound(query.ShipmentId));
        }

        ShipmentItemResponse[] items = (await multi.ReadAsync<ShipmentItemResponse>()).ToArray();
        return head.ToResponse(items);
    }

    private static string Sql(string where) =>
        $"""
        SELECT
            s.id, s.shipment_number, s.order_id, s.order_number, s.recipient_name, s.shipping_street,
            s.shipping_city, s.shipping_country, s.shipping_postal_code, s.status, s.carrier, s.tracking_code,
            s.created_at_utc, s.dispatched_at_utc, s.delivered_at_utc
        FROM shipments.shipments s
        {where};

        SELECT
            si.id, si.product_id, si.sku, si.product_name, si.quantity
        FROM shipments.shipment_items si
        JOIN shipments.shipments s ON s.id = si.shipment_id
        {where}
        ORDER BY si.sku ASC;
        """;
}

internal static class GetShipmentByIdEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/shipments/{id:guid}", async (
            ClaimsPrincipal claims,
            Guid id,
            GetShipmentByIdQueryHandler handler,
            CancellationToken cancellationToken) =>
        {
            if (!claims.TryGetCustomerScope(Permissions.ManageShipments, out Guid? customerId))
            {
                return Results.Unauthorized();
            }

            Result<ShipmentResponse> result = await handler.Handle(new GetShipmentByIdQuery(id, customerId), cancellationToken);
            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ReadShipments)
        .WithTags(Tags.Shipments);
    }
}
