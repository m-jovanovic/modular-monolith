using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Catalog.Application.Products.UpdateProductDetails;

public sealed record UpdateProductDetailsCommand(
    Guid ProductId,
    string Name,
    string Description,
    int WeightGrams) : ICommand;
