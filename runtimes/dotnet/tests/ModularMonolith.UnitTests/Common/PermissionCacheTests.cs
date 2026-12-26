using System.Security.Claims;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Authorization;
using Microsoft.Extensions.Caching.Memory;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Options;
using ModularMonolith.Common;
using ModularMonolith.Common.Auth;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using Xunit;

namespace ModularMonolith.UnitTests.Common;

public sealed class PermissionCacheTests
{
    private static readonly IConfiguration Configuration = new ConfigurationBuilder()
        .AddInMemoryCollection(new Dictionary<string, string?> { ["Jwt:SecretKey"] = new('k', 64) })
        .Build();

    [Fact]
    public async Task ResolvingPermissions_PreservesRegisteredPoliciesWithoutMutatingSharedOptions()
    {
        ServiceCollection services = new();
        services.AddCommonInfrastructure(Configuration, "permission-tests", isDevelopment: false);
        services.AddAuthorization(options => options.AddPolicy("configured", policy => policy.RequireAuthenticatedUser()));
        await using ServiceProvider provider = services.BuildServiceProvider();
        var policies = provider.GetRequiredService<IAuthorizationPolicyProvider>();
        var options = provider.GetRequiredService<IOptions<AuthorizationOptions>>().Value;

        Assert.NotNull(await policies.GetPolicyAsync(SystemPermissions.Read));
        Assert.Null(options.GetPolicy(SystemPermissions.Read));
        Assert.Same(options.GetPolicy("configured"), await policies.GetPolicyAsync("configured"));
    }

    [Fact]
    public async Task ALookupStartedBeforeEviction_CannotRestoreRevokedPermissions()
    {
        ServiceCollection services = new();
        services.AddCommonInfrastructure(Configuration, "permission-tests", isDevelopment: false);
        services.AddSingleton<IPermissionService, ChangingPermissions>();
        await using ServiceProvider provider = services.BuildServiceProvider();
        IClaimsTransformation transform = provider.GetRequiredService<IClaimsTransformation>();

        await transform.TransformAsync(NewPrincipal());
        ClaimsPrincipal next = await transform.TransformAsync(NewPrincipal());

        Assert.Equal("stored@example.test", next.GetInternalUserEmail());
        Assert.False(next.HasClaim(CustomClaims.Permission, SystemPermissions.Manage));
        Assert.True(next.HasClaim(CustomClaims.Permission, SystemPermissions.Read));
    }

    private static ClaimsPrincipal NewPrincipal() =>
        new(new ClaimsIdentity([new Claim(CustomClaims.Sub, "test-user"), new Claim("email", "provider@example.test")], "test"));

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

            return Task.FromResult(Result.Success(new PermissionsResponse(_userId, "stored@example.test", [permission])));
        }

        public Task<bool> AdminExistsAsync(CancellationToken cancellationToken = default) => Task.FromResult(true);

        public Task<Result<PermissionsResponse>> GetOrProvisionExternalUserAsync(
            ExternalIdentityInfo externalIdentity, CancellationToken cancellationToken = default) =>
            throw new NotSupportedException();
    }
}
