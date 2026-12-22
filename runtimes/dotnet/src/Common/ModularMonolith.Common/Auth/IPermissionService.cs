using ModularMonolith.Common.Domain;

namespace ModularMonolith.Common.Auth;

public sealed record PermissionsResponse(Guid UserId, string Email, HashSet<string> Permissions);

/// <param name="FirstAdmin">Asks for the Admin role while there is no administrator.</param>
public sealed record ExternalIdentityInfo(
    string IdentityId,
    string Email,
    string FirstName,
    string LastName,
    bool FirstAdmin = false);

public interface IPermissionService
{
    Task<Result<PermissionsResponse>> GetUserPermissionsAsync(
        string identityId,
        CancellationToken cancellationToken = default);

    /// <summary>Tells whether any active user has the Admin role.</summary>
    Task<bool> AdminExistsAsync(CancellationToken cancellationToken = default);

    Task<Result<PermissionsResponse>> GetOrProvisionExternalUserAsync(
        ExternalIdentityInfo externalIdentity,
        CancellationToken cancellationToken = default);
}
