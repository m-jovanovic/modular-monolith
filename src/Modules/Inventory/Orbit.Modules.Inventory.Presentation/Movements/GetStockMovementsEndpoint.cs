using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Inventory.Application.Movements.GetStockMovements;

namespace Orbit.Modules.Inventory.Presentation.Movements;

internal sealed class GetStockMovementsEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/inventory/movements", async (
            Guid? productId,
            int? limit,
            IQueryHandler<GetStockMovementsQuery, IReadOnlyCollection<StockMovementResponse>> handler,
            CancellationToken cancellationToken) =>
        {
            Result<IReadOnlyCollection<StockMovementResponse>> result =
                await handler.Handle(new GetStockMovementsQuery(productId, limit ?? 50), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ReadInventory)
        .WithTags(Tags.Inventory);
    }
}
