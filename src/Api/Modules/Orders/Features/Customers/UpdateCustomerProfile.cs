using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Orders.Database;
using ModularMonolith.Modules.Orders.Domain.Customers;
using ModularMonolith.Modules.Users.Contracts;

namespace ModularMonolith.Modules.Orders.Features.Customers;

internal sealed class UserProfileUpdatedIntegrationEventHandler(
    OrdersDb db)
    : IntegrationEventHandler<UserProfileUpdatedIntegrationEvent>
{
    public override Task Handle(
        UserProfileUpdatedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default) =>
        db.UpdateCustomerNameAsync(
            integrationEvent.UserId,
            integrationEvent.FirstName.Trim(),
            integrationEvent.LastName.Trim(),
            cancellationToken);
}
