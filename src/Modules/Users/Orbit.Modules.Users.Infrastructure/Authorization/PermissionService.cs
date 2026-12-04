using Orbit.Common.Application.Authorization;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Users.Application.Authentication.ProvisionExternalUser;
using Orbit.Modules.Users.Application.Users.GetUserPermissions;

namespace Orbit.Modules.Users.Infrastructure.Authorization;

internal sealed class PermissionService(
    IQueryHandler<GetUserPermissionsQuery, PermissionsResponse> queryHandler,
    ICommandHandler<ProvisionExternalUserCommand, Guid> provisionHandler) : IPermissionService
{
    public async Task<Result<PermissionsResponse>> GetUserPermissionsAsync(
        string identityId,
        CancellationToken cancellationToken = default)
    {
        return await queryHandler.Handle(new GetUserPermissionsQuery(identityId), cancellationToken);
    }

    public async Task<Result<PermissionsResponse>> GetOrProvisionExternalUserAsync(
        ExternalIdentityInfo externalIdentity,
        CancellationToken cancellationToken = default)
    {
        Result<Guid> provisioned = await provisionHandler.Handle(
            new ProvisionExternalUserCommand(
                externalIdentity.IdentityId,
                externalIdentity.Email,
                externalIdentity.FirstName,
                externalIdentity.LastName),
            cancellationToken);

        if (provisioned.IsFailure)
        {
            return Result.Failure<PermissionsResponse>(provisioned.Error);
        }

        return await queryHandler.Handle(
            new GetUserPermissionsQuery(externalIdentity.IdentityId),
            cancellationToken);
    }
}
