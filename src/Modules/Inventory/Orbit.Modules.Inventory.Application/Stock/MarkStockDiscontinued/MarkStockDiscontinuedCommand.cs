using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Inventory.Application.Stock.MarkStockDiscontinued;

public sealed record MarkStockDiscontinuedCommand(Guid ProductId) : ICommand;
