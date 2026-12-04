using System.Security.Claims;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Authorization;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Options;
using Orbit.Common.Application.Authorization;
using Orbit.Common.Application.Caching;
using Orbit.Common.Domain;
using Orbit.Common.Infrastructure.Authentication;

namespace Orbit.Common.Infrastructure.Authorization;

internal sealed class PermissionRequirement(string permission) : IAuthorizationRequirement
{
    public string Permission { get; } = permission;
}

internal sealed class LocalPermissionsIdentity : ClaimsIdentity;

internal sealed class PermissionAuthorizationHandler : AuthorizationHandler<PermissionRequirement>
{
    protected override Task HandleRequirementAsync(
        AuthorizationHandlerContext context,
        PermissionRequirement requirement)
    {
        if (context.User.Identity is { IsAuthenticated: true } &&
            context.User.Identities.OfType<LocalPermissionsIdentity>()
                .Any(identity => identity.HasClaim(CustomClaims.Permission, requirement.Permission)))
        {
            context.Succeed(requirement);
        }

        return Task.CompletedTask;
    }
}

internal sealed class PermissionAuthorizationPolicyProvider(IOptions<AuthorizationOptions> options)
    : DefaultAuthorizationPolicyProvider(options)
{
    private readonly AuthorizationOptions _authorizationOptions = options.Value;
    private readonly Lock _sync = new();

    public override async Task<AuthorizationPolicy?> GetPolicyAsync(string policyName)
    {
        AuthorizationPolicy? policy = await base.GetPolicyAsync(policyName);
        if (policy is not null)
        {
            return policy;
        }

        lock (_sync)
        {
            AuthorizationPolicy? existing = _authorizationOptions.GetPolicy(policyName);
            if (existing is not null)
            {
                return existing;
            }

            AuthorizationPolicy permissionPolicy = new AuthorizationPolicyBuilder()
                .AddRequirements(new PermissionRequirement(policyName))
                .Build();

            _authorizationOptions.AddPolicy(policyName, permissionPolicy);
            return permissionPolicy;
        }
    }
}

internal sealed class CustomClaimsTransformation(
    IServiceScopeFactory scopeFactory,
    ICacheService cacheService,
    IOptions<AuthenticationSettings> authSettings) : IClaimsTransformation
{
    private readonly AuthenticationSettings _auth = authSettings.Value;

    public async Task<ClaimsPrincipal> TransformAsync(ClaimsPrincipal principal)
    {
        if (principal.Identity is not { IsAuthenticated: true } ||
            principal.Identities.Any(identity => identity is LocalPermissionsIdentity))
        {
            return principal;
        }

        // External tokens authenticate a subject. Orbit alone supplies permissions and its user ID.
        foreach (ClaimsIdentity identity in principal.Identities)
        {
            foreach (Claim claim in identity.Claims.Where(c =>
                         string.Equals(c.Type, CustomClaims.Permission, StringComparison.OrdinalIgnoreCase) ||
                         string.Equals(c.Type, CustomClaims.InternalUserId, StringComparison.OrdinalIgnoreCase)).ToArray())
            {
                identity.RemoveClaim(claim);
            }
        }

        string? identityId = _auth.IsOidcMode
            ? principal.GetOidcIdentityId(_auth.Oidc)
            : principal.GetIdentityId(_auth.Oidc.IdentityClaimType);
        if (identityId is null)
        {
            return principal;
        }

        string cacheKey = $"auth:permissions:{identityId}";

        PermissionsResponse? permissions = await cacheService.GetAsync<PermissionsResponse>(cacheKey);
        if (permissions is null)
        {
            await using AsyncServiceScope scope = scopeFactory.CreateAsyncScope();
            IPermissionService permissionService = scope.ServiceProvider.GetRequiredService<IPermissionService>();

            Result<PermissionsResponse> result = await permissionService.GetUserPermissionsAsync(identityId);

            // Just-In-Time (JIT) local user provisioning for plug-and-play external OIDC Identity Providers
            if (result.IsFailure && _auth.IsOidcMode && _auth.Oidc.AutoProvisionUsers)
            {
                ExternalIdentityInfo? externalIdentity = principal.TryExtractExternalIdentity(_auth.Oidc);
                if (externalIdentity is not null)
                {
                    result = await permissionService.GetOrProvisionExternalUserAsync(externalIdentity);
                }
            }

            if (result is not PermissionsResponse resolvedPermissions)
            {
                return principal;
            }

            permissions = resolvedPermissions;
            await cacheService.SetAsync(cacheKey, permissions, TimeSpan.FromMinutes(5));
        }

        LocalPermissionsIdentity claimsIdentity = new();
        claimsIdentity.AddClaim(new Claim(CustomClaims.InternalUserId, permissions.UserId.ToString()));
        if (!principal.HasClaim(c => c.Type == CustomClaims.Sub && Guid.TryParse(c.Value, out _)))
        {
            claimsIdentity.AddClaim(new Claim(CustomClaims.Sub, permissions.UserId.ToString()));
        }

        foreach (string permission in permissions.Permissions)
        {
            claimsIdentity.AddClaim(new Claim(CustomClaims.Permission, permission));
        }

        principal.AddIdentity(claimsIdentity);
        return principal;
    }
}
