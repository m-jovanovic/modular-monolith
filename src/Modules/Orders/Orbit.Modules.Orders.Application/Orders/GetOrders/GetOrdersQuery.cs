using Orbit.Common.Application.Messaging;
using Orbit.Common.Application.Paging;
using Orbit.Modules.Orders.Application.Orders.GetOrderById;

namespace Orbit.Modules.Orders.Application.Orders.GetOrders;

public sealed record GetOrdersQuery(
    Guid? CustomerId,
    string? Status,
    int Page = 1,
    int PageSize = 25) : IQuery<PagedList<OrderResponse>>;
