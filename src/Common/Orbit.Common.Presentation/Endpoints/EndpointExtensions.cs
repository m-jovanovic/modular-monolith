using System.Security.Claims;
using System.Reflection;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Routing;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.DependencyInjection.Extensions;

namespace Orbit.Common.Presentation.Endpoints;

public static class EndpointExtensions
{
    public static IServiceCollection AddEndpoints(this IServiceCollection services, params Assembly[] assemblies)
    {
        ServiceDescriptor[] serviceDescriptors = assemblies
            .SelectMany(a => a.GetTypes())
            .Where(type => type is { IsAbstract: false, IsInterface: false } &&
                           type.IsAssignableTo(typeof(IEndpoint)))
            .Select(type => ServiceDescriptor.Transient(typeof(IEndpoint), type))
            .ToArray();

        services.TryAddEnumerable(serviceDescriptors);

        return services;
    }

    public static IApplicationBuilder MapEndpoints(
        this WebApplication app,
        RouteGroupBuilder? routeGroupBuilder = null)
    {
        IEnumerable<IEndpoint> endpoints = app.Services.GetRequiredService<IEnumerable<IEndpoint>>();

        IEndpointRouteBuilder builder = routeGroupBuilder is null ? app : routeGroupBuilder;

        foreach (IEndpoint endpoint in endpoints)
        {
            endpoint.MapEndpoint(builder);
        }

        return app;
    }

    public static bool TryGetCustomerScope(
        this ClaimsPrincipal principal,
        string managePermission,
        out Guid? customerId,
        bool mineOnly = false)
    {
        customerId = null;
        if (!mineOnly && principal.HasClaim("permission", managePermission))
        {
            return true;
        }

        if (!Guid.TryParse(principal.FindFirstValue("orbit_uid"), out Guid owner))
        {
            return false;
        }

        customerId = owner;
        return true;
    }

    public static RouteHandlerBuilder RequirePermission(
        this RouteHandlerBuilder app,
        string permission)
    {
        return app.RequireAuthorization(permission);
    }
}
