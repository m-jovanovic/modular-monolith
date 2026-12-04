using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Users.Application.Users.ChangeUserRole;

namespace Orbit.Modules.Users.Presentation.Users;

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
