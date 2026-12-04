using Orbit.Common.Application.EventBus;
using Orbit.Modules.Orders.Domain.Abstractions;
using Orbit.Modules.Orders.Domain.Customers;
using Orbit.Modules.Users.IntegrationEvents;

namespace Orbit.Modules.Orders.Application.Customers.UpdateCustomerProfile;

public sealed class UserProfileUpdatedIntegrationEventHandler(
    ICustomerRepository customerRepository,
    IOrdersUnitOfWork unitOfWork)
    : IntegrationEventHandler<UserProfileUpdatedIntegrationEvent>
{
    public override async Task Handle(
        UserProfileUpdatedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Customer? existing = await customerRepository.GetByIdAsync(integrationEvent.UserId, cancellationToken);
        if (existing is null)
        {
            return;
        }

        existing.UpdateName(integrationEvent.FirstName, integrationEvent.LastName);
        await unitOfWork.SaveChangesAsync(cancellationToken);
    }
}
