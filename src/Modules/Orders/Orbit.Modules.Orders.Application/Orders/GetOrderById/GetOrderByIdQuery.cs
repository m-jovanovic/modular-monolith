using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Orders.Application.Orders.GetOrderById;

public sealed record GetOrderByIdQuery(Guid OrderId, Guid? CustomerId = null) : IQuery<OrderResponse>;
