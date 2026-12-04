using Orbit.Common.Application.Messaging;
using Orbit.Common.Application.Paging;
using Orbit.Modules.Catalog.Application.Products.GetProductById;

namespace Orbit.Modules.Catalog.Application.Products.SearchProducts;

public sealed record SearchProductsQuery(
    string? SearchTerm,
    Guid? CategoryId,
    string? Status,
    int Page = 1,
    int PageSize = 25) : IQuery<PagedList<ProductResponse>>;
