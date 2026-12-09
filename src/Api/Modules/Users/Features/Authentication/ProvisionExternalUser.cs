using FluentValidation;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Modules.Users.Database;
using ModularMonolith.Modules.Users.Domain.Users;

namespace ModularMonolith.Modules.Users.Features.Authentication;

public sealed record ProvisionExternalUserCommand(
    string IdentityId,
    string Email,
    string FirstName,
    string LastName);

internal sealed class ProvisionExternalUserCommandHandler(
    TimeProvider timeProvider,
    IValidator<ProvisionExternalUserCommand> validator,
    UsersDb db)
{
    public async Task<Result<Guid>> Handle(
        ProvisionExternalUserCommand command,
        CancellationToken cancellationToken = default)
    {
        if (await validator.ValidateToErrorAsync(command, cancellationToken) is Error validationError)
        {
            return validationError;
        }

        User? byIdentity = await db.GetByIdentityIdAsync(command.IdentityId.Trim(), cancellationToken);
        if (byIdentity is not null)
        {
            return byIdentity.Id;
        }

        string normalizedEmail = command.Email.Trim().ToLowerInvariant();
        if (await db.EmailExistsAsync(normalizedEmail, cancellationToken))
        {
            return UserErrors.EmailAlreadyInUse;
        }

        Result<User> created = User.CreateFromExternalIdentity(
            command.IdentityId,
            normalizedEmail,
            command.FirstName,
            command.LastName,
            Role.Customer,
            timeProvider.GetUtcNow().UtcDateTime);

        if (created is not User provisionedUser)
        {
            return created.Error;
        }

        await db.Session.InTransactionAsync(() => db.InsertAsync(provisionedUser, cancellationToken), cancellationToken);

        return provisionedUser.Id;
    }
}

internal sealed class ProvisionExternalUserCommandValidator : AbstractValidator<ProvisionExternalUserCommand>
{
    public ProvisionExternalUserCommandValidator()
    {
        RuleFor(c => c.IdentityId).NotEmpty().MaximumLength(128);
        RuleFor(c => c.Email).NotEmpty().MaximumLength(256);
        RuleFor(c => c.FirstName).NotEmpty().MaximumLength(100);
        RuleFor(c => c.LastName).NotEmpty().MaximumLength(100);
    }
}
