using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Orders.Domain.Abstractions;
using Orbit.Modules.Orders.Domain.Customers;

namespace Orbit.Modules.Orders.Application.Customers.UpsertCustomer;

internal sealed class UpsertCustomerCommandHandler(
    ICustomerRepository customerRepository,
    IDateTimeProvider dateTimeProvider,
    IOrdersUnitOfWork unitOfWork) : ICommandHandler<UpsertCustomerCommand>
{
    public async Task<Result> Handle(UpsertCustomerCommand command, CancellationToken cancellationToken = default)
    {
        Customer? existing = await customerRepository.GetByIdAsync(command.CustomerId, cancellationToken);
        if (existing is null)
        {
            Customer created = Customer.Create(
                command.CustomerId,
                command.Email,
                command.FirstName,
                command.LastName,
                dateTimeProvider.UtcNow);
            customerRepository.Insert(created);
        }
        else
        {
            existing.UpdateName(command.FirstName, command.LastName);
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
