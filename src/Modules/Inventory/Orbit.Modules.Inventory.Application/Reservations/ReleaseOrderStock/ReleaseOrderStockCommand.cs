using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Inventory.Application.Reservations.ReleaseOrderStock;

public sealed record ReleaseOrderStockCommand(Guid OrderId, string OrderNumber) : ICommand;
