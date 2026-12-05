using System.Security.Claims;
using Microsoft.AspNetCore.Builder;

namespace ModularMonolith.Common.Web;

public static class EndpointExtensions
{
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

        if (!Guid.TryParse(principal.FindFirstValue("modular_monolith_uid"), out Guid owner))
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
