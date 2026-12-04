using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Catalog.Application.Products.PublishProduct;

public sealed record PublishProductCommand(Guid ProductId) : ICommand;
