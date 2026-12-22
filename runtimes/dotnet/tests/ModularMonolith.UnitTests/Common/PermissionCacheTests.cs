using System.Security.Claims;
using Microsoft.AspNetCore.Authentication;
using Microsoft.Extensions.Caching.Memory;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using ModularMonolith.Common;
using ModularMonolith.Common.Auth;
using ModularMonolith.Common.Domain;
using Xunit;

namespace ModularMonolith.UnitTests.Common;

public sealed class PermissionCacheTests
{
    [Fact]
    public async Task ALookupStartedBeforeEviction_CannotRestoreRevokedPermissions()
    {
        ServiceCollection services = new();
        services.AddCommonInfrastructure(new ConfigurationBuilder().Build(), "permission-tests");
        services.AddSingleton<IPermissionService, ChangingPermissions>();
        await using ServiceProvider provider = services.BuildServiceProvider();
        IClaimsTransformation transform = provider.GetRequiredService<IClaimsTransformation>();

        await transform.TransformAsync(NewPrincipal());
        ClaimsPrincipal next = await transform.TransformAsync(NewPrincipal());

        Assert.False(next.HasClaim(CustomClaims.Permission, SystemPermissions.Manage));
        Assert.True(next.HasClaim(CustomClaims.Permission, SystemPermissions.Read));
    }

    private static ClaimsPrincipal NewPrincipal() =>
        new(new ClaimsIdentity([new Claim(CustomClaims.Sub, "test-user")], "test"));

    private sealed class ChangingPermissions(IMemoryCache cache) : IPermissionService
    {
        private readonly Guid _userId = Guid.NewGuid();
        private bool _firstRead = true;

        public Task<Result<PermissionsResponse>> GetUserPermissionsAsync(
            string identityId, CancellationToken cancellationToken = default)
        {
            string permission = _firstRead ? SystemPermissions.Manage : SystemPermissions.Read;
            if (_firstRead)
            {
                // The role change commits after the query reads the old grants but before it returns.
                _firstRead = false;
                PermissionCache.Evict(cache, identityId);
            }

            return Task.FromResult(Result.Success(new PermissionsResponse(_userId, [permission])));
        }

        public Task<Result<PermissionsResponse>> GetOrProvisionExternalUserAsync(
            ExternalIdentityInfo externalIdentity, CancellationToken cancellationToken = default) =>
            throw new NotSupportedException();
    }
}
