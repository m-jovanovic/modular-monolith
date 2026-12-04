using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Exceptions;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Users.Application.Users.GetUser;
using Orbit.Modules.Users.Domain.Users;
using Orbit.Modules.Users.IntegrationEvents;

namespace Orbit.Modules.Users.Application.Authentication.RegisterUser;

internal sealed class UserRegisteredDomainEventHandler(
    IQueryHandler<GetUserQuery, UserResponse> getUserHandler,
    IEventBus eventBus) : DomainEventHandler<UserRegisteredDomainEvent>
{
    public override async Task Handle(
        UserRegisteredDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        Result<UserResponse> result = await getUserHandler.Handle(
            new GetUserQuery(domainEvent.UserId),
            cancellationToken);

        if (result is not UserResponse userResponse)
        {
            throw new OrbitException(nameof(GetUserQuery), result.Error);
        }

        await eventBus.PublishAsync(
            new UserRegisteredIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                userResponse.Id,
                userResponse.Email,
                userResponse.FirstName,
                userResponse.LastName),
            cancellationToken);
    }
}
