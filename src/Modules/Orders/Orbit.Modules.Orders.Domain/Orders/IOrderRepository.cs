namespace Orbit.Modules.Orders.Domain.Orders;

public interface IOrderRepository
{
    Task<Order?> GetByIdAsync(Guid id, CancellationToken cancellationToken = default);

    void Insert(Order order);
}
