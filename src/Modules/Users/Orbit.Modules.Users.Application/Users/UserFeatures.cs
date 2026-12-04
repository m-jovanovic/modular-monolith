using System.Data.Common;
using Dapper;
using FluentValidation;
using Orbit.Common.Application.Authorization;
using Orbit.Common.Application.Caching;
using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Exceptions;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Users.Domain.Abstractions;
using Orbit.Modules.Users.Domain.Users;
using Orbit.Modules.Users.IntegrationEvents;

namespace Orbit.Modules.Users.Application.Users;

public sealed record UserResponse(
    Guid Id,
    string Email,
    string FirstName,
    string LastName,
    bool IsActive,
    DateTime CreatedAtUtc,
    IReadOnlyCollection<string> Roles);

public sealed record AuthTokenResponse(
    string AccessToken,
    Guid UserId,
    string Email,
    string FirstName,
    string LastName,
    IReadOnlyCollection<string> Roles,
    IReadOnlyCollection<string> Permissions);

// 1. RegisterUser
public sealed record RegisterUserCommand(
    string Email,
    string Password,
    string FirstName,
    string LastName,
    string? RoleName = null) : ICommand<Guid>;

internal sealed class RegisterUserCommandValidator : AbstractValidator<RegisterUserCommand>
{
    public RegisterUserCommandValidator()
    {
        RuleFor(c => c.Email).NotEmpty().EmailAddress().MaximumLength(256);
        RuleFor(c => c.Password).NotEmpty().MinimumLength(8).MaximumLength(128);
        RuleFor(c => c.FirstName).NotEmpty().MaximumLength(100);
        RuleFor(c => c.LastName).NotEmpty().MaximumLength(100);
    }
}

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

// 1b. ProvisionExternalUser (Just-In-Time OIDC Identity Sync)
public sealed record ProvisionExternalUserCommand(
    string IdentityId,
    string Email,
    string FirstName,
    string LastName) : ICommand<Guid>;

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

internal sealed class UserRegisteredDomainEventHandler(
    IQueryHandler<GetUserQuery, UserResponse> getUserHandler,
    IEventBus eventBus) : DomainEventHandler<UserRegisteredDomainEvent>
{
    public override async Task Handle(
        UserRegisteredDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        Result<UserResponse> result = await getUserHandler.Handle(
            new GetUserQuery(domainEvent.UserId),
            cancellationToken);

        if (result is not UserResponse userResponse)
        {
            throw new OrbitException(nameof(GetUserQuery), result.Error);
        }

        await eventBus.PublishAsync(
            new UserRegisteredIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                userResponse.Id,
                userResponse.Email,
                userResponse.FirstName,
                userResponse.LastName),
            cancellationToken);
    }
}

// 2. LoginUser
public sealed record LoginUserCommand(string Email, string Password) : ICommand<AuthTokenResponse>;

internal sealed class LoginUserCommandValidator : AbstractValidator<LoginUserCommand>
{
    public LoginUserCommandValidator()
    {
        RuleFor(c => c.Email).NotEmpty().EmailAddress();
        RuleFor(c => c.Password).NotEmpty();
    }
}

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

// 3. UpdateUserProfile
public sealed record UpdateUserProfileCommand(Guid UserId, string FirstName, string LastName) : ICommand;

internal sealed class UpdateUserProfileCommandValidator : AbstractValidator<UpdateUserProfileCommand>
{
    public UpdateUserProfileCommandValidator()
    {
        RuleFor(c => c.UserId).NotEmpty();
        RuleFor(c => c.FirstName).NotEmpty().MaximumLength(100);
        RuleFor(c => c.LastName).NotEmpty().MaximumLength(100);
    }
}

internal sealed class UpdateUserProfileCommandHandler(
    IUserRepository userRepository,
    IUsersUnitOfWork unitOfWork) : ICommandHandler<UpdateUserProfileCommand>
{
    public async Task<Result> Handle(UpdateUserProfileCommand command, CancellationToken cancellationToken = default)
    {
        User? user = await userRepository.GetByIdAsync(command.UserId, cancellationToken);
        if (user is null)
        {
            return Result.Failure(UserErrors.NotFound(command.UserId));
        }

        Result result = user.UpdateProfile(command.FirstName, command.LastName);
        if (result.IsFailure)
        {
            return result;
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

internal sealed class UserProfileUpdatedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<UserProfileUpdatedDomainEvent>
{
    public override async Task Handle(
        UserProfileUpdatedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new UserProfileUpdatedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.UserId,
                domainEvent.FirstName,
                domainEvent.LastName),
            cancellationToken);
    }
}

// 4. ChangeUserRole
public sealed record ChangeUserRoleCommand(Guid UserId, string RoleName) : ICommand;

internal sealed class ChangeUserRoleCommandValidator : AbstractValidator<ChangeUserRoleCommand>
{
    public ChangeUserRoleCommandValidator()
    {
        RuleFor(c => c.UserId).NotEmpty();
        RuleFor(c => c.RoleName).NotEmpty().MaximumLength(50);
    }
}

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

// 5. GetUserQuery (Dapper strictly scoped to users schema)
public sealed record GetUserQuery(Guid UserId) : IQuery<UserResponse>;

internal sealed class GetUserQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetUserQuery, UserResponse>
{
    public async Task<Result<UserResponse>> Handle(GetUserQuery query, CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                u.id AS Id,
                u.email AS Email,
                u.first_name AS FirstName,
                u.last_name AS LastName,
                u.is_active AS IsActive,
                u.created_at_utc AS CreatedAtUtc,
                ur.role_name AS RoleName
            FROM users.users u
            LEFT JOIN users.user_roles ur ON ur.user_id = u.id
            WHERE u.id = @UserId
            """;

        IEnumerable<UserRow> rows = await connection.QueryAsync<UserRow>(sql, query);
        UserRow[] materialized = rows.ToArray();

        if (materialized.Length == 0)
        {
            return Result.Failure<UserResponse>(UserErrors.NotFound(query.UserId));
        }

        UserRow first = materialized[0];
        string[] roles = materialized
            .Where(r => !string.IsNullOrWhiteSpace(r.RoleName))
            .Select(r => r.RoleName!)
            .Distinct(StringComparer.Ordinal)
            .OrderBy(r => r, StringComparer.Ordinal)
            .ToArray();

        return new UserResponse(
            first.Id,
            first.Email,
            first.FirstName,
            first.LastName,
            first.IsActive,
            first.CreatedAtUtc,
            roles);
    }

    private sealed class UserRow
    {
        public Guid Id { get; init; }
        public string Email { get; init; } = string.Empty;
        public string FirstName { get; init; } = string.Empty;
        public string LastName { get; init; } = string.Empty;
        public bool IsActive { get; init; }
        public DateTime CreatedAtUtc { get; init; }
        public string? RoleName { get; init; }
    }
}

// 6. GetUsersQuery
public sealed record GetUsersQuery : IQuery<IReadOnlyCollection<UserResponse>>;

internal sealed class GetUsersQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetUsersQuery, IReadOnlyCollection<UserResponse>>
{
    public async Task<Result<IReadOnlyCollection<UserResponse>>> Handle(
        GetUsersQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                u.id AS Id,
                u.email AS Email,
                u.first_name AS FirstName,
                u.last_name AS LastName,
                u.is_active AS IsActive,
                u.created_at_utc AS CreatedAtUtc,
                ur.role_name AS RoleName
            FROM users.users u
            LEFT JOIN users.user_roles ur ON ur.user_id = u.id
            ORDER BY u.created_at_utc DESC
            """;

        IEnumerable<UserFlatRow> rows = await connection.QueryAsync<UserFlatRow>(sql);

        UserResponse[] users = rows
            .GroupBy(r => r.Id)
            .Select(g =>
            {
                UserFlatRow head = g.First();
                string[] roles = g
                    .Where(x => !string.IsNullOrWhiteSpace(x.RoleName))
                    .Select(x => x.RoleName!)
                    .Distinct(StringComparer.Ordinal)
                    .OrderBy(x => x, StringComparer.Ordinal)
                    .ToArray();

                return new UserResponse(
                    head.Id,
                    head.Email,
                    head.FirstName,
                    head.LastName,
                    head.IsActive,
                    head.CreatedAtUtc,
                    roles);
            })
            .ToArray();

        return Result.Success<IReadOnlyCollection<UserResponse>>(users);
    }

    private sealed class UserFlatRow
    {
        public Guid Id { get; init; }
        public string Email { get; init; } = string.Empty;
        public string FirstName { get; init; } = string.Empty;
        public string LastName { get; init; } = string.Empty;
        public bool IsActive { get; init; }
        public DateTime CreatedAtUtc { get; init; }
        public string? RoleName { get; init; }
    }
}

// 7. GetUserPermissionsQuery
public sealed record GetUserPermissionsQuery(string IdentityId) : IQuery<PermissionsResponse>;

internal sealed class GetUserPermissionsQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetUserPermissionsQuery, PermissionsResponse>
{
    public async Task<Result<PermissionsResponse>> Handle(
        GetUserPermissionsQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT DISTINCT
                u.id AS UserId,
                rp.permission_code AS Permission
            FROM users.users u
            JOIN users.user_roles ur ON ur.user_id = u.id
            JOIN users.role_permissions rp ON rp.role_name = ur.role_name
            WHERE u.identity_id = @IdentityId AND u.is_active = TRUE
            """;

        List<UserPermissionRow> rows = (await connection.QueryAsync<UserPermissionRow>(sql, query)).AsList();

        if (rows.Count == 0)
        {
            return Result.Failure<PermissionsResponse>(
                Error.NotFound("Users.PermissionsNotFound", $"No active permissions found for identity '{query.IdentityId}'."));
        }

        return new PermissionsResponse(
            rows[0].UserId,
            rows.Select(r => r.Permission).ToHashSet(StringComparer.Ordinal));
    }

    private sealed class UserPermissionRow
    {
        public Guid UserId { get; init; }
        public string Permission { get; init; } = string.Empty;
    }
}
