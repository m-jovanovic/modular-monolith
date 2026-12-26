using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Orders.Database;
using ModularMonolith.Modules.Orders.Domain.Customers;
using ModularMonolith.Modules.Users.Contracts;

namespace ModularMonolith.Modules.Orders.Features.Customers;

public sealed record UpsertCustomerCommand(
    Guid CustomerId,
    string Email,
    string FirstName,
    string LastName,
    DateTime ProfileUpdatedAtUtc);

internal sealed class UpsertCustomerCommandHandler(
    TimeProvider timeProvider,
    OrdersDb db)
{
    public Task Handle(UpsertCustomerCommand command, CancellationToken cancellationToken = default)
    {
        // One statement, so a Users event and a first order for the same customer can't race into a duplicate
        // key, and Users events handled out of order leave the newest profile.
        Customer customer = Customer.Create(
            command.CustomerId,
            command.Email,
            command.FirstName,
            command.LastName,
            timeProvider.GetUtcNow().UtcDateTime,
            command.ProfileUpdatedAtUtc);

        return db.UpsertCustomerProfileAsync(customer, cancellationToken);
    }
}

internal sealed class UserRegisteredIntegrationEventHandler(
    UpsertCustomerCommandHandler handler)
    : IntegrationEventHandler<UserRegisteredIntegrationEvent>
{
    public override Task Handle(
        UserRegisteredIntegrationEvent integrationEvent,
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
