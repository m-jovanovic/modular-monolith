using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Inventory.Application.Stock.GetStockItems;

namespace Orbit.Modules.Inventory.Presentation.Stock;

internal sealed class GetStockItemsEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/inventory/stock", async (
            bool? lowStockOnly,
            IQueryHandler<GetStockItemsQuery, IReadOnlyCollection<StockItemResponse>> handler,
            CancellationToken cancellationToken) =>
        {
            Result<IReadOnlyCollection<StockItemResponse>> result =
                await handler.Handle(new GetStockItemsQuery(lowStockOnly ?? false), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .AllowAnonymous()
        .WithTags(Tags.Inventory);
    }
}
