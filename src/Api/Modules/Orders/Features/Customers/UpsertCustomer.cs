using Microsoft.EntityFrameworkCore;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Orders.Database;
using ModularMonolith.Modules.Orders.Domain.Customers;
using ModularMonolith.Modules.Users.Contracts;

namespace ModularMonolith.Modules.Orders.Features.Customers;

public sealed record UpsertCustomerCommand(
    Guid CustomerId,
    string Email,
    string FirstName,
    string LastName);

internal sealed class UpsertCustomerCommandHandler(
    TimeProvider timeProvider,
    OrdersDbContext dbContext)
{
    public async Task<Result> Handle(UpsertCustomerCommand command, CancellationToken cancellationToken = default)
    {
        // One statement, so a registration event and a first order for the same customer can't race into a
        // duplicate key: whichever lands second updates the name (or, for the order path, leaves the row alone).
        Customer customer = Customer.Create(
            command.CustomerId,
            command.Email,
            command.FirstName,
            command.LastName,
            timeProvider.GetUtcNow().UtcDateTime);

        await dbContext.Database.ExecuteSqlAsync(
            $"""
            INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc)
            VALUES ({customer.Id}, {customer.Email}, {customer.FirstName}, {customer.LastName}, {customer.CreatedAtUtc})
            ON CONFLICT (id) DO UPDATE SET first_name = EXCLUDED.first_name, last_name = EXCLUDED.last_name
            """,
            cancellationToken);

        return Result.Success();
    }
}

internal sealed class UserRegisteredIntegrationEventHandler(
    UpsertCustomerCommandHandler handler)
    : IntegrationEventHandler<UserRegisteredIntegrationEvent>
{
    public override async Task Handle(
        UserRegisteredIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new UpsertCustomerCommand(
                integrationEvent.UserId,
                integrationEvent.Email,
                integrationEvent.FirstName,
                integrationEvent.LastName),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new AppException(nameof(UpsertCustomerCommand), result.Error);
        }
    }
}
