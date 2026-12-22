using System.Security.Claims;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Authorization.Policy;
using Microsoft.AspNetCore.Http;
using Microsoft.Extensions.Caching.Memory;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Options;
using ModularMonolith.Common.Domain;

namespace ModularMonolith.Common.Auth;

public static class SystemPermissions
{
    public const string Read = "system:read";
    public const string Manage = "system:manage";
}

/// <summary>Permissions resolved for a user are cached per identity; the Users module evicts on role and status changes.</summary>
public static class PermissionCache
{
    public static readonly TimeSpan Lifetime = TimeSpan.FromMinutes(1);
    private static readonly Lock Sync = new();
    private static long _generation;

    public static string Key(string identityId) => $"auth:permissions:{identityId}";

    internal static long Generation => Volatile.Read(ref _generation);

    public static void Evict(IMemoryCache cache, string identityId)
    {
        lock (Sync)
        {
            _generation++;
            cache.Remove(Key(identityId));
        }
    }

    internal static void StoreIfCurrent(IMemoryCache cache, string key, PermissionsResponse permissions, long generation)
    {
        // A role change during any lookup skips that fill. Existing entries for other users stay cached.
        lock (Sync)
        {
            if (generation == _generation)
            {
                cache.Set(key, permissions, Lifetime);
            }
        }
    }
}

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

/// <summary>
/// Answers 401 instead of 403 when no active user matches the token: whatever its signature says, an unknown or
/// deactivated user holds no valid token.
/// </summary>
internal sealed class UnknownUserResultHandler : IAuthorizationMiddlewareResultHandler
{
    private readonly AuthorizationMiddlewareResultHandler _defaultHandler = new();

    public Task HandleAsync(
        RequestDelegate next,
        HttpContext context,
        AuthorizationPolicy policy,
        PolicyAuthorizationResult authorizeResult)
    {
        bool isUnknown = authorizeResult.Forbidden && !context.User.Identities.Any(i => i is LocalPermissionsIdentity);
        return _defaultHandler.HandleAsync(
            next, context, policy, isUnknown ? PolicyAuthorizationResult.Challenge() : authorizeResult);
    }
}

internal sealed class PermissionAuthorizationPolicyProvider(IOptions<AuthorizationOptions> options)
    : DefaultAuthorizationPolicyProvider(options)
{
    // The middleware caches the combined policy per endpoint. Keep the shared policy map read-only
    // while concurrent requests resolve permissions for the first time.
    public override bool AllowsCachingPolicies => true;

    public override async Task<AuthorizationPolicy?> GetPolicyAsync(string policyName) =>
        await base.GetPolicyAsync(policyName) ?? new AuthorizationPolicyBuilder()
            .AddRequirements(new PermissionRequirement(policyName))
            .Build();
}

internal sealed class CustomClaimsTransformation(
    IServiceScopeFactory scopeFactory,
    IMemoryCache memoryCache,
    IOptions<AuthenticationSettings> authSettings,
    IOptions<FirstAdminOptions> firstAdminOptions) : IClaimsTransformation
{
    private readonly AuthenticationSettings _auth = authSettings.Value;
    private readonly string _firstAdminSubject = firstAdminOptions.Value.OidcSubject.Trim();

    public async Task<ClaimsPrincipal> TransformAsync(ClaimsPrincipal principal)
    {
        if (principal.Identity is not { IsAuthenticated: true } ||
            principal.Identities.Any(identity => identity is LocalPermissionsIdentity))
        {
            return principal;
        }

        // External tokens authenticate a subject. The Users module alone supplies permissions and its user ID.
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

        string cacheKey = PermissionCache.Key(identityId);

        PermissionsResponse? permissions = memoryCache.Get<PermissionsResponse>(cacheKey);
        if (permissions is null)
        {
            long generation = PermissionCache.Generation;
            await using AsyncServiceScope scope = scopeFactory.CreateAsyncScope();
            IPermissionService permissionService = scope.ServiceProvider.GetRequiredService<IPermissionService>();

            Result<PermissionsResponse> result = await permissionService.GetUserPermissionsAsync(identityId);

            // Just-In-Time (JIT) local user provisioning for plug-and-play external OIDC Identity Providers.
            // The configured first administrator is provisioned even without it, and promoted if already known.
            // With an administrator in place that subject is an ordinary one.
            bool isFirstAdmin = _auth.IsOidcMode &&
                _firstAdminSubject.Length > 0 &&
                string.Equals(principal.FindSubject(_auth.Oidc.IdentityClaimType), _firstAdminSubject, StringComparison.Ordinal) &&
                !await permissionService.AdminExistsAsync();
            if (_auth.IsOidcMode && (isFirstAdmin || (result.IsFailure && _auth.Oidc.AutoProvisionUsers)))
            {
                ExternalIdentityInfo? externalIdentity = principal.TryExtractExternalIdentity(_auth.Oidc);
                if (externalIdentity is not null)
                {
                    result = await permissionService.GetOrProvisionExternalUserAsync(
                        externalIdentity with { FirstAdmin = isFirstAdmin });
                }
            }

            if (result is not PermissionsResponse resolvedPermissions)
            {
                return principal;
            }

            permissions = resolvedPermissions;
            PermissionCache.StoreIfCurrent(memoryCache, cacheKey, permissions, generation);
        }

        LocalPermissionsIdentity claimsIdentity = new();
        claimsIdentity.AddClaim(new Claim(ClaimTypes.Email, permissions.Email));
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
