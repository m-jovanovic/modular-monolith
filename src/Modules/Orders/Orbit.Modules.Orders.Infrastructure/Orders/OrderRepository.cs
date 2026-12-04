using Microsoft.EntityFrameworkCore;
using Orbit.Modules.Orders.Domain.Orders;

namespace Orbit.Modules.Orders.Infrastructure.Orders;

internal sealed class OrderRepository(OrdersDbContext dbContext) : IOrderRepository
{
    public async Task<Order?> GetByIdAsync(Guid id, CancellationToken cancellationToken = default) =>
        await dbContext.Orders
            .Include(o => o.Items)
            .SingleOrDefaultAsync(o => o.Id == id, cancellationToken);

    public void Insert(Order order) => dbContext.Orders.Add(order);
}
