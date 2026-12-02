using Microsoft.AspNetCore.Routing;

namespace Orbit.Common.Presentation.Endpoints;

public interface IEndpoint
{
    void MapEndpoint(IEndpointRouteBuilder app);
}
