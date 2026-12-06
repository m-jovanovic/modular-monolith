using FluentValidation;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Configuration;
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
    UsersDbContext dbContext)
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
        User? user = await dbContext.Users.Include(u => u.Roles).SingleOrDefaultAsync(u => u.Email == normalizedEmail, cancellationToken);

        if (user is null || string.IsNullOrWhiteSpace(user.PasswordHash))
        {
            // Constant-work verification against dummy Argon2id hash to mitigate email-enumeration timing leaks
            _ = PasswordHasher.Verify(command.Password, DummyArgon2idHash);
            return Result.Failure<AuthTokenResponse>(UserErrors.InvalidCredentials);
        }

        if (!PasswordHasher.Verify(command.Password, user.PasswordHash))
        {
            return Result.Failure<AuthTokenResponse>(UserErrors.InvalidCredentials);
        }

        if (!user.IsActive)
        {
            return Result.Failure<AuthTokenResponse>(UserErrors.Deactivated);
        }

        if (!user.PasswordHash.StartsWith("$argon2id$", StringComparison.Ordinal))
        {
            user.UpgradePasswordHash(PasswordHasher.Hash(command.Password));
            await dbContext.SaveChangesAsync(cancellationToken);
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
            IConfiguration configuration,
            LoginUserCommandHandler handler,
            CancellationToken cancellationToken) =>
        {
            if (string.Equals(configuration["Authentication:Mode"], "Oidc", StringComparison.OrdinalIgnoreCase))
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
        .WithTags(Tags.Users);
    }

    internal sealed record Request(string Email, string Password);
}
