using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Users.Application.Users.GetUser;
using Orbit.Modules.Users.Application.Users.GetUsers;

namespace Orbit.Modules.Users.Presentation.Users;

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
