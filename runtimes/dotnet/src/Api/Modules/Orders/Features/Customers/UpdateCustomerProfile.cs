using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Users.Contracts;

namespace ModularMonolith.Modules.Orders.Features.Customers;

internal sealed class UserProfileUpdatedIntegrationEventHandler(
    UpsertCustomerCommandHandler handler)
    : IntegrationEventHandler<UserProfileUpdatedIntegrationEvent>
{
    public override Task Handle(
        UserProfileUpdatedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default) =>
        handler.Handle(
            new UpsertCustomerCommand(
                integrationEvent.UserId,
                integrationEvent.Email,
                integrationEvent.FirstName,
                integrationEvent.LastName,
                integrationEvent.OccurredOnUtc),
            cancellationToken);
}
