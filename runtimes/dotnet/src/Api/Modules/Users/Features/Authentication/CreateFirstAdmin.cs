using ModularMonolith.Common.Domain;
using ModularMonolith.Modules.Users.Database;
using ModularMonolith.Modules.Users.Domain.Users;

namespace ModularMonolith.Modules.Users.Features.Authentication;

/// <summary>Carries the operator's configuration. No endpoint sends it.</summary>
public sealed record CreateFirstAdminCommand(string Email, string Password);

/// <summary>
/// Gives a new installation its first administrator. It does nothing once any active user has the Admin role, so the
/// configuration can stay in place.
/// </summary>
internal sealed class CreateFirstAdminCommandHandler(RegisterUserCommandHandler registerUser, UsersDb db)
{
    /// <summary>Returns true when it created or promoted the administrator, and false when there already is one.</summary>
    public async Task<Result<bool>> Handle(CreateFirstAdminCommand command, CancellationToken cancellationToken = default)
    {
        if (await db.AdminExistsAsync(cancellationToken))
        {
            return false;
        }

        Result<Guid> registered = await registerUser.Handle(
            new RegisterUserCommand(command.Email, command.Password, "First", "Administrator"),
            Role.Admin,
            cancellationToken);
        if (registered.IsSuccess)
        {
            return true;
        }

        if (registered.Error != UserErrors.EmailAlreadyInUse)
        {
            return registered.Error;
        }

        // Registration is open and emails are not verified, so the email alone proves nothing. Only an account that
        // also has the configured password belongs to the operator.
        User? user = await db.GetByEmailAsync(command.Email.Trim().ToLowerInvariant(), cancellationToken);
        if (user is not { IsActive: true, PasswordHash: string passwordHash } ||
            !await PasswordHasher.VerifyAsync(command.Password, passwordHash, cancellationToken))
        {
            return UserErrors.FirstAdminEmailTaken;
        }

        await PromoteAsync(db, user.Id, cancellationToken);
        return true;
    }

    /// <summary>Replaces an active user's roles with Admin. The row stays locked until commit.</summary>
    internal static Task PromoteAsync(UsersDb db, Guid userId, CancellationToken cancellationToken) =>
        db.Session.InTransactionAsync(
            async () =>
            {
                if (await db.GetForUpdateAsync(userId, cancellationToken) is { IsActive: true } user)
                {
                    user.SetSingleRole(Role.Admin);
                    await db.ReplaceRolesAsync(user, cancellationToken);
                }
            },
            cancellationToken);
}
