using System.Text.Json.Serialization;
using FluentValidation;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.Extensions.Options;
using ModularMonolith.Common;
using ModularMonolith.Common.Auth;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using ModularMonolith.Modules.Users.Database;
using ModularMonolith.Modules.Users.Domain.Users;
using ModularMonolith.Modules.Users.Features.Users;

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
    GetUserPermissionsQueryHandler permissionsQueryHandler,
    IValidator<LoginUserCommand> validator,
    UsersDb db)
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

        string normalizedEmail = command.Email.Trim().ToLowerInvariant();
        User? user = await db.GetByEmailAsync(normalizedEmail, cancellationToken);

        // Argon2id takes tens of milliseconds of CPU: the connection goes back to the pool first, and the
        // permissions query below then never asks for a second connection while this request holds one.
        await db.Session.ReleaseConnectionAsync();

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

        if (!user.IsActive)
        {
            return Result.Failure<AuthTokenResponse>(UserErrors.Deactivated);
        }

        Result<PermissionsResponse> permissionsResult = await permissionsQueryHandler.Handle(
            new GetUserPermissionsQuery(user.IdentityId),
            cancellationToken);
        if (permissionsResult.IsFailure)
        {
            // An account may have no grants, or it may have been deactivated during password verification.
            User? current = await db.GetByIdentityIdAsync(user.IdentityId, cancellationToken);
            if (current is null || current.Id != user.Id || !current.IsActive)
            {
                return Result.Failure<AuthTokenResponse>(UserErrors.Deactivated);
            }

            user = current;
        }

        string[] roles = user.Roles.Select(r => r.Name).OrderBy(r => r, StringComparer.Ordinal).ToArray();
        string token = jwtProvider.CreateToken(user.Id, user.IdentityId, user.Email, roles);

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
