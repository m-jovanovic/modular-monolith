using Orbit.Common.Application.Caching;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Users.Domain.Abstractions;
using Orbit.Modules.Users.Domain.Users;

namespace Orbit.Modules.Users.Application.Users.ChangeUserRole;

internal sealed class ChangeUserRoleCommandHandler(
    IUserRepository userRepository,
    ICacheService cacheService,
    IUsersUnitOfWork unitOfWork) : ICommandHandler<ChangeUserRoleCommand>
{
    public async Task<Result> Handle(ChangeUserRoleCommand command, CancellationToken cancellationToken = default)
    {
        Role? role = Role.FromName(command.RoleName.Trim());
        if (role is null)
        {
            return Result.Failure(UserErrors.InvalidRole(command.RoleName));
        }

        User? user = await userRepository.GetByIdAsync(command.UserId, cancellationToken);
        if (user is null)
        {
            return Result.Failure(UserErrors.NotFound(command.UserId));
        }

        user.SetSingleRole(role);
        await unitOfWork.SaveChangesAsync(cancellationToken);
        await cacheService.RemoveAsync($"auth:permissions:{user.IdentityId}", cancellationToken);

        return Result.Success();
    }
}
