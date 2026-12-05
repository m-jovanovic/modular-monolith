using Microsoft.EntityFrameworkCore;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Orders.Database;
using ModularMonolith.Modules.Orders.Domain.Customers;
using ModularMonolith.Modules.Users.Contracts;

namespace ModularMonolith.Modules.Orders.Features.Customers;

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
