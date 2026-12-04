using Microsoft.EntityFrameworkCore;
using Orbit.Modules.Orders.Domain.Customers;

namespace Orbit.Modules.Orders.Infrastructure.Customers;

internal sealed class CustomerRepository(OrdersDbContext dbContext) : ICustomerRepository
{
    public async Task<Customer?> GetByIdAsync(Guid id, CancellationToken cancellationToken = default) =>
        await dbContext.Customers.SingleOrDefaultAsync(c => c.Id == id, cancellationToken);

    public void Insert(Customer customer) => dbContext.Customers.Add(customer);
}
