using System.Security.Claims;
using Microsoft.AspNetCore.Builder;
using ModularMonolith.Common.Auth;

namespace ModularMonolith.Common.Web;

public static class EndpointExtensions
{
    // A provider subject can also be a GUID. Only the user ID resolved by Users identifies a local owner.
    public static bool TryGetInternalUserId(this ClaimsPrincipal principal, out Guid userId) =>
        Guid.TryParse(principal.FindFirstValue(CustomClaims.InternalUserId), out userId);

    public static string? GetInternalUserEmail(this ClaimsPrincipal principal) =>
        principal.Identities.OfType<LocalPermissionsIdentity>().FirstOrDefault()?.FindFirst(ClaimTypes.Email)?.Value;

    public static bool TryGetCustomerScope(
        this ClaimsPrincipal principal,
        string managePermission,
        out Guid? customerId,
        bool mineOnly = false)
    {
        customerId = null;
        if (!mineOnly && principal.HasClaim(CustomClaims.Permission, managePermission))
        {
            return true;
        }

        if (!principal.TryGetInternalUserId(out Guid owner))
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
