using System.Text.Json.Serialization;
using FluentValidation;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.Extensions.Options;
using ModularMonolith.Common;
using ModularMonolith.Common.Auth;
using ModularMonolith.Common.Database;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using ModularMonolith.Modules.Users.Domain.Users;

namespace ModularMonolith.Modules.Users.Features.Authentication;

public sealed record LoginUserCommand(string Email, string Password);

public sealed record AuthTokenResponse(
    string AccessToken,
    Guid UserId,
    string Email,
    string FirstName,
    string LastName,
    IReadOnlyCollection<string> Roles,
    IReadOnlyCollection<string> Permissions);

internal sealed class LoginUserCommandHandler(
    JwtProvider jwtProvider,
    IValidator<LoginUserCommand> validator,
    DbSession session)
{
    private const string DummyArgon2idHash =
        "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY";

    public async Task<Result<AuthTokenResponse>> Handle(
        LoginUserCommand command,
        CancellationToken cancellationToken = default)
    {
        if (await validator.ValidateToErrorAsync(command, cancellationToken) is Error validationError)
        {
            return validationError;
        }

        Credentials? user = await session.QuerySingleOrDefaultAsync<Credentials>(
            "SELECT id, identity_id, password_hash FROM users.users WHERE email = @Email",
            new { Email = command.Email.Trim().ToLowerInvariant() },
            cancellationToken);

        // Return the pooled connection while Argon2id verifies the password.
        await session.ReleaseConnectionAsync();

        if (user is null || string.IsNullOrWhiteSpace(user.PasswordHash))
        {
            // Constant-work verification against dummy Argon2id hash to mitigate email-enumeration timing leaks
            _ = await PasswordHasher.VerifyAsync(command.Password, DummyArgon2idHash, cancellationToken);
            return Result.Failure<AuthTokenResponse>(UserErrors.InvalidCredentials);
        }

        if (!await PasswordHasher.VerifyAsync(command.Password, user.PasswordHash, cancellationToken))
        {
            return Result.Failure<AuthTokenResponse>(UserErrors.InvalidCredentials);
        }

        // Read the account and grants in one snapshot after hashing. Active users may have no grants.
        List<LoginRow> rows = await session.QueryAsync<LoginRow>(
            """
            SELECT u.email, u.first_name, u.last_name, ur.role_name, rp.permission_code
            FROM users.users u
            LEFT JOIN users.user_roles ur ON ur.user_id = u.id
            LEFT JOIN users.role_permissions rp ON rp.role_name = ur.role_name
            WHERE u.id = @Id AND u.identity_id = @IdentityId AND u.is_active
            """,
            new { user.Id, user.IdentityId },
            cancellationToken);
        if (rows.Count == 0)
        {
            return Result.Failure<AuthTokenResponse>(UserErrors.Deactivated);
        }

        LoginRow current = rows[0];
        string[] roles = rows.Select(r => r.RoleName).OfType<string>().Distinct(StringComparer.Ordinal)
            .Where(name => Role.FromName(name) is not null).Order(StringComparer.Ordinal).ToArray();
        string[] permissions = rows.Select(r => r.PermissionCode).OfType<string>().Distinct(StringComparer.Ordinal)
            .Order(StringComparer.Ordinal).ToArray();
        string token = jwtProvider.CreateToken(user.Id, user.IdentityId, current.Email, roles);

        return new AuthTokenResponse(
            token,
            user.Id,
            current.Email,
            current.FirstName,
            current.LastName,
            roles,
            permissions);
    }

    private sealed record Credentials(Guid Id, string IdentityId, string? PasswordHash);
    private sealed record LoginRow(string Email, string FirstName, string LastName, string? RoleName, string? PermissionCode);
}

internal sealed class LoginUserCommandValidator : AbstractValidator<LoginUserCommand>
{
    public LoginUserCommandValidator()
    {
        RuleFor(c => c.Email).NotEmpty().EmailAddress();
        RuleFor(c => c.Password).NotEmpty();
    }
}

internal static class LoginUserEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/users/login", async (
            Request request,
            IOptions<AuthenticationSettings> authSettings,
            LoginUserCommandHandler handler,
            CancellationToken cancellationToken) =>
        {
            if (authSettings.Value.IsOidcMode)
            {
                return ApiResults.Problem(Result.Failure(Error.Problem(
                    "Users.LocalAuthDisabled",
                    "Local password login is disabled when Authentication:Mode is set to 'Oidc'. Obtain a bearer token from your configured Identity Provider.")));
            }

            Result<AuthTokenResponse> result = await handler.Handle(
                new LoginUserCommand(request.Email, request.Password),
                cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .AllowAnonymous()
        .RequireRateLimiting(RateLimiting.AuthPolicy)
        .WithTags(Tags.Users);
    }

    internal sealed record Request(string Email, [property: JsonConverter(typeof(PasswordTextConverter))] string Password);
}
