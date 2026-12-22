using ModularMonolith.Common.Domain;

namespace ModularMonolith.Modules.Users.Domain.Users;

public static class UserErrors
{
    public static Error NotFound(Guid userId) =>
        Error.NotFound("Users.NotFound", $"The user with identifier '{userId}' was not found.");

    public static readonly Error EmailAlreadyInUse =
        Error.Conflict("Users.EmailAlreadyInUse", "The specified email address is already registered.");

    /// <summary>Somebody registered the configured email with another password.</summary>
    public static readonly Error FirstAdminEmailTaken =
        Error.Conflict("Users.FirstAdminEmailTaken", "The first administrator's email is already registered with a different password.");

    public static readonly Error InvalidCredentials =
        Error.Problem("Users.InvalidCredentials", "Invalid email or password.");

    /// <summary>The change would leave nobody who can manage users.</summary>
    public static readonly Error LastAdministrator =
        Error.Conflict("Users.LastAdministrator", "At least one active administrator must remain.");

    public static readonly Error Deactivated =
        Error.Problem("Users.Deactivated", "This user account has been deactivated.");

    public static Error InvalidRole(string roleName) =>
        Error.Problem("Users.InvalidRole", $"The role '{roleName}' is not recognized.");
}
