using System.Security.Claims;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Users.Application.Users.GetUser;

namespace Orbit.Modules.Users.Presentation.Users;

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
