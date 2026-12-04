using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Inventory.Application.Reservations.CommitDispatchedStock;

public sealed record CommitDispatchedStockCommand(Guid OrderId, string ShipmentNumber) : ICommand;
