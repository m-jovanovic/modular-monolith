using Microsoft.EntityFrameworkCore;
using Orbit.Common.EventBus;
using Orbit.Modules.Orders.Database;
using Orbit.Modules.Orders.Domain.Customers;
using Orbit.Modules.Users.Contracts;

namespace Orbit.Modules.Orders.Features.Customers;

internal sealed class UserProfileUpdatedIntegrationEventHandler(
    OrdersDbContext dbContext)
    : IntegrationEventHandler<UserProfileUpdatedIntegrationEvent>
{
    public override async Task Handle(
        UserProfileUpdatedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Customer? existing = await dbContext.Customers.SingleOrDefaultAsync(c => c.Id == integrationEvent.UserId, cancellationToken);
        if (existing is null)
        {
            return;
        }

        existing.UpdateName(integrationEvent.FirstName, integrationEvent.LastName);
        await dbContext.SaveChangesAsync(cancellationToken);
    }
}
