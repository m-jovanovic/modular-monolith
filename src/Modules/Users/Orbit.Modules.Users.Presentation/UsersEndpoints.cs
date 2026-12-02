using System.Reflection;
using System.Security.Claims;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Users.Application.Users;

namespace Orbit.Modules.Users.Presentation;

public static class AssemblyReference
{
    public static readonly Assembly Assembly = typeof(AssemblyReference).Assembly;
}

internal static class Tags
{
    internal const string Users = "Users";
}

internal static class Permissions
{
    internal const string GetUser = "users:read";
    internal const string ModifyUser = "users:modify";
}

internal sealed class RegisterUserEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/users/register", async (
            Request request,
            Microsoft.Extensions.Configuration.IConfiguration configuration,
            ICommandHandler<RegisterUserCommand, Guid> handler,
            CancellationToken cancellationToken) =>
        {
            if (string.Equals(configuration["Authentication:Mode"], "Oidc", StringComparison.OrdinalIgnoreCase))
            {
                return ApiResults.Problem(Result.Failure(Error.Problem(
                    "Users.LocalAuthDisabled",
                    "Local password registration is disabled when Authentication:Mode is set to 'Oidc'. Authenticate via your configured Identity Provider.")));
            }

            Result<Guid> result = await handler.Handle(
                new RegisterUserCommand(
                    request.Email,
                    request.Password,
                    request.FirstName,
                    request.LastName),
                cancellationToken);

            return result.Match(
                id => Results.Created($"/api/users/{id}", new { userId = id }),
                ApiResults.Problem);
        })
        .AllowAnonymous()
        .WithTags(Tags.Users);
    }

    internal sealed record Request(string Email, string Password, string FirstName, string LastName);
}

internal sealed class LoginUserEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/users/login", async (
            Request request,
            Microsoft.Extensions.Configuration.IConfiguration configuration,
            ICommandHandler<LoginUserCommand, AuthTokenResponse> handler,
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

internal sealed class GetCurrentUserEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/users/me", async (
            ClaimsPrincipal claims,
            IQueryHandler<GetUserQuery, UserResponse> handler,
            CancellationToken cancellationToken) =>
        {
            string? sub = claims.FindFirstValue("orbit_uid")
                ?? claims.FindFirstValue("sub")
                ?? claims.FindFirstValue(ClaimTypes.NameIdentifier);
            if (!Guid.TryParse(sub, out Guid userId))
            {
                return Results.Unauthorized();
            }

            Result<UserResponse> result = await handler.Handle(new GetUserQuery(userId), cancellationToken);
            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.GetUser)
        .WithTags(Tags.Users);
    }
}

internal sealed class GetUsersEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/users", async (
            IQueryHandler<GetUsersQuery, IReadOnlyCollection<UserResponse>> handler,
            CancellationToken cancellationToken) =>
        {
            Result<IReadOnlyCollection<UserResponse>> result =
                await handler.Handle(new GetUsersQuery(), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyUser)
        .WithTags(Tags.Users);
    }
}

internal sealed class UpdateUserProfileEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPut("api/users/me/profile", async (
            ClaimsPrincipal claims,
            Request request,
            ICommandHandler<UpdateUserProfileCommand> handler,
            CancellationToken cancellationToken) =>
        {
            string? sub = claims.FindFirstValue("orbit_uid")
                ?? claims.FindFirstValue("sub")
                ?? claims.FindFirstValue(ClaimTypes.NameIdentifier);
            if (!Guid.TryParse(sub, out Guid userId))
            {
                return Results.Unauthorized();
            }

            Result result = await handler.Handle(
                new UpdateUserProfileCommand(userId, request.FirstName, request.LastName),
                cancellationToken);

            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.GetUser)
        .WithTags(Tags.Users);
    }

    internal sealed record Request(string FirstName, string LastName);
}

internal sealed class ChangeUserRoleEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPut("api/users/{id:guid}/role", async (
            Guid id,
            Request request,
            ICommandHandler<ChangeUserRoleCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(
                new ChangeUserRoleCommand(id, request.RoleName),
                cancellationToken);

            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyUser)
        .WithTags(Tags.Users);
    }

    internal sealed record Request(string RoleName);
}
