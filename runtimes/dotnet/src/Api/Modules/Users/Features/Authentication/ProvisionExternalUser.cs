using FluentValidation;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Modules.Users.Database;
using ModularMonolith.Modules.Users.Domain.Users;
using Npgsql;

namespace ModularMonolith.Modules.Users.Features.Authentication;

/// <param name="FirstAdmin">Asks for the Admin role, which is granted only while there is no administrator.</param>
public sealed record ProvisionExternalUserCommand(
    string IdentityId,
    string Email,
    string FirstName,
    string LastName,
    bool FirstAdmin = false);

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

        string identityId = command.IdentityId.Trim();
        User? byIdentity = await db.GetByIdentityIdAsync(identityId, cancellationToken);
        Role role = command.FirstAdmin && !await db.AdminExistsAsync(cancellationToken) ? Role.Admin : Role.Customer;
        if (byIdentity is not null)
        {
            if (role == Role.Admin)
            {
                await CreateFirstAdminCommandHandler.PromoteAsync(db, byIdentity.Id, cancellationToken);
            }

            return byIdentity.Id;
        }

        string normalizedEmail = command.Email.Trim().ToLowerInvariant();
        // A concurrent sign-in can claim both keys after the identity lookup. Resolve the winner
        // on insert conflict so a matching subject succeeds and a different one never links by email.
        Result<User> created = User.CreateFromExternalIdentity(
            command.IdentityId,
            normalizedEmail,
            command.FirstName,
            command.LastName,
            role,
            timeProvider.GetUtcNow().UtcDateTime);

        if (created is not User provisionedUser)
        {
            return created.Error;
        }

        try
        {
            await db.Session.InTransactionAsync(() => db.InsertAsync(provisionedUser, cancellationToken), cancellationToken);
        }
        catch (PostgresException ex) when (ex.SqlState == PostgresErrorCodes.UniqueViolation)
        {
            // A concurrent first sign-in of the same identity provisioned it first, or another account took the email.
            if (await db.GetByIdentityIdAsync(identityId, cancellationToken) is User provisionedConcurrently)
            {
                return provisionedConcurrently.Id;
            }

            return UserErrors.EmailAlreadyInUse;
        }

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
