using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Orders.Application.Orders.GetOrdersOverview;

public sealed record GetOrdersOverviewQuery(Guid? CustomerId = null) : IQuery<OrdersOverviewResponse>;
