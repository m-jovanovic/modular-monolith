using System.Security.Claims;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Users.Application.Users.UpdateUserProfile;

namespace Orbit.Modules.Users.Presentation.Users;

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
