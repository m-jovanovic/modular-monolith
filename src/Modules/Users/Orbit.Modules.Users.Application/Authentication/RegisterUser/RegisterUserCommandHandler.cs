using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Users.Domain.Abstractions;
using Orbit.Modules.Users.Domain.Users;

namespace Orbit.Modules.Users.Application.Authentication.RegisterUser;

internal sealed class RegisterUserCommandHandler(
    IUserRepository userRepository,
    IPasswordHasher passwordHasher,
    IDateTimeProvider dateTimeProvider,
    IUsersUnitOfWork unitOfWork) : ICommandHandler<RegisterUserCommand, Guid>
{
    public async Task<Result<Guid>> Handle(RegisterUserCommand command, CancellationToken cancellationToken = default)
    {
        string normalizedEmail = command.Email.Trim().ToLowerInvariant();
        if (await userRepository.ExistsByEmailAsync(normalizedEmail, cancellationToken))
        {
            return Result.Failure<Guid>(UserErrors.EmailAlreadyInUse);
        }

        Role targetRole = string.IsNullOrWhiteSpace(command.RoleName)
            ? Role.Customer
            : Role.FromName(command.RoleName.Trim())!;

        if (targetRole is null)
        {
            return Result.Failure<Guid>(UserErrors.InvalidRole(command.RoleName!));
        }

        string passwordHash = passwordHasher.Hash(command.Password);
        Result<User> createResult = User.Create(
            normalizedEmail,
            command.FirstName,
            command.LastName,
            passwordHash,
            targetRole,
            dateTimeProvider.UtcNow);

        if (createResult is not User newUser)
        {
            return createResult.Error;
        }

        userRepository.Insert(newUser);
        await unitOfWork.SaveChangesAsync(cancellationToken);

        return newUser.Id;
    }
}
