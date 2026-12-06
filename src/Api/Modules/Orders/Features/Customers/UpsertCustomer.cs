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
        Customer? existing = await dbContext.Customers.SingleOrDefaultAsync(c => c.Id == command.CustomerId, cancellationToken);
        if (existing is null)
        {
            Customer created = Customer.Create(
                command.CustomerId,
                command.Email,
                command.FirstName,
                command.LastName,
                timeProvider.GetUtcNow().UtcDateTime);
            dbContext.Customers.Add(created);
        }
        else
        {
            existing.UpdateName(command.FirstName, command.LastName);
        }

        await dbContext.SaveChangesAsync(cancellationToken);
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
