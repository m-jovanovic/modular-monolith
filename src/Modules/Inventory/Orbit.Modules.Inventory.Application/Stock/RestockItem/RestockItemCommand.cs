using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Inventory.Application.Stock.RestockItem;

public sealed record RestockItemCommand(Guid ProductId, int Quantity, string Reference) : ICommand;
