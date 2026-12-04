using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Catalog.Application.Products.GetProductById;

public sealed record GetProductByIdQuery(Guid ProductId) : IQuery<ProductResponse>;
