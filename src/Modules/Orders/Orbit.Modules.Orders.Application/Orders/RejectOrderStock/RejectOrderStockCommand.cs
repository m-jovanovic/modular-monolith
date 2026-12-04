using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Orders.Application.Orders.RejectOrderStock;

public sealed record RejectOrderStockCommand(Guid OrderId, string Reason) : ICommand;
