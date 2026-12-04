using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Inventory.Application.Stock.GetStockByProduct;
using Orbit.Modules.Inventory.Application.Stock.GetStockItems;

namespace Orbit.Modules.Inventory.Presentation.Stock;

internal sealed class GetStockByProductEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/inventory/stock/{productId:guid}", async (
            Guid productId,
            IQueryHandler<GetStockByProductQuery, StockItemResponse> handler,
            CancellationToken cancellationToken) =>
        {
            Result<StockItemResponse> result =
                await handler.Handle(new GetStockByProductQuery(productId), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .AllowAnonymous()
        .WithTags(Tags.Inventory);
    }
}
