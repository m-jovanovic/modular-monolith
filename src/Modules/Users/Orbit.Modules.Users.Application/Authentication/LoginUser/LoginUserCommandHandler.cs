using Orbit.Common.Application.Authorization;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Users.Application.Users.GetUserPermissions;
using Orbit.Modules.Users.Domain.Abstractions;
using Orbit.Modules.Users.Domain.Users;

namespace Orbit.Modules.Users.Application.Authentication.LoginUser;

internal sealed class LoginUserCommandHandler(
    IUserRepository userRepository,
    IPasswordHasher passwordHasher,
    IJwtProvider jwtProvider,
    IUsersUnitOfWork unitOfWork,
    IQueryHandler<GetUserPermissionsQuery, PermissionsResponse> permissionsQueryHandler)
    : ICommandHandler<LoginUserCommand, AuthTokenResponse>
{
    private const string DummyArgon2idHash =
        "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$ZQGE5cINHkJEr8WLJJ+pZuuJIGyZXKzd6vwppSnqIYE";

    public async Task<Result<AuthTokenResponse>> Handle(
        LoginUserCommand command,
        CancellationToken cancellationToken = default)
    {
        string normalizedEmail = command.Email.Trim().ToLowerInvariant();
        User? user = await userRepository.GetByEmailAsync(normalizedEmail, cancellationToken);

        if (user is null || string.IsNullOrWhiteSpace(user.PasswordHash))
        {
            // Constant-work verification against dummy Argon2id hash to mitigate email-enumeration timing leaks
            _ = passwordHasher.Verify(command.Password, DummyArgon2idHash);
            return Result.Failure<AuthTokenResponse>(UserErrors.InvalidCredentials);
        }

        if (!passwordHasher.Verify(command.Password, user.PasswordHash))
        {
            return Result.Failure<AuthTokenResponse>(UserErrors.InvalidCredentials);
        }

        if (!user.IsActive)
        {
            return Result.Failure<AuthTokenResponse>(UserErrors.Deactivated);
        }

        if (!user.PasswordHash.StartsWith("$argon2id$", StringComparison.Ordinal))
        {
            user.UpgradePasswordHash(passwordHasher.Hash(command.Password));
            await unitOfWork.SaveChangesAsync(cancellationToken);
        }

        string[] roles = user.Roles.Select(r => r.Name).OrderBy(r => r, StringComparer.Ordinal).ToArray();
        string token = jwtProvider.CreateToken(user.Id, user.IdentityId, user.Email, roles);

        Result<PermissionsResponse> permissionsResult = await permissionsQueryHandler.Handle(
            new GetUserPermissionsQuery(user.IdentityId),
            cancellationToken);

        string[] permissions = permissionsResult is PermissionsResponse perms
            ? perms.Permissions.OrderBy(p => p, StringComparer.Ordinal).ToArray()
            : [];

        return new AuthTokenResponse(
            token,
            user.Id,
            user.Email,
            user.FirstName,
            user.LastName,
            roles,
            permissions);
    }
}
