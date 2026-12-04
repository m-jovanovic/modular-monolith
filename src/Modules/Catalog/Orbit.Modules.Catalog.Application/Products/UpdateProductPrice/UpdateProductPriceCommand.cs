using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Catalog.Application.Products.UpdateProductPrice;

public sealed record UpdateProductPriceCommand(Guid ProductId, decimal UnitPrice) : ICommand;
