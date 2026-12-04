using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Catalog.Application.Products.DiscontinueProduct;

public sealed record DiscontinueProductCommand(Guid ProductId) : ICommand;
