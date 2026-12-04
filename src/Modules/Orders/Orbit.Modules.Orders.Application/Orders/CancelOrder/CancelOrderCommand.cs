using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Orders.Application.Orders.CancelOrder;

public sealed record CancelOrderCommand(Guid OrderId, string Reason, Guid? CustomerId = null) : ICommand;
