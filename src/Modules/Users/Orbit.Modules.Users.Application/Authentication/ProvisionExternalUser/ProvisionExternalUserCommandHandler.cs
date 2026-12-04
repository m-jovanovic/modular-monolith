using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Users.Domain.Abstractions;
using Orbit.Modules.Users.Domain.Users;

namespace Orbit.Modules.Users.Application.Authentication.ProvisionExternalUser;

internal sealed class ProvisionExternalUserCommandHandler(
    IUserRepository userRepository,
    IDateTimeProvider dateTimeProvider,
    IUsersUnitOfWork unitOfWork) : ICommandHandler<ProvisionExternalUserCommand, Guid>
{
    public async Task<Result<Guid>> Handle(
        ProvisionExternalUserCommand command,
        CancellationToken cancellationToken = default)
    {
        User? byIdentity = await userRepository.GetByIdentityIdAsync(command.IdentityId.Trim(), cancellationToken);
        if (byIdentity is not null)
        {
            return byIdentity.Id;
        }

        string normalizedEmail = command.Email.Trim().ToLowerInvariant();
        User? byEmail = await userRepository.GetByEmailAsync(normalizedEmail, cancellationToken);
        if (byEmail is not null)
        {
            byEmail.LinkExternalIdentity(command.IdentityId);
            await unitOfWork.SaveChangesAsync(cancellationToken);
            return byEmail.Id;
        }

        Result<User> created = User.CreateFromExternalIdentity(
            command.IdentityId,
            normalizedEmail,
            command.FirstName,
            command.LastName,
            Role.Customer,
            dateTimeProvider.UtcNow);

        if (created is not User provisionedUser)
        {
            return created.Error;
        }

        userRepository.Insert(provisionedUser);
        await unitOfWork.SaveChangesAsync(cancellationToken);

        return provisionedUser.Id;
    }
}
