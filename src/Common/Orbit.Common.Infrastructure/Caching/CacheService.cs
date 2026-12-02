using Microsoft.Extensions.Caching.Memory;
using Orbit.Common.Application.Caching;

namespace Orbit.Common.Infrastructure.Caching;

internal sealed class CacheService(IMemoryCache memoryCache) : ICacheService
{
    private static readonly TimeSpan DefaultExpiration = TimeSpan.FromMinutes(5);

    public Task<T?> GetAsync<T>(string key, CancellationToken cancellationToken = default)
    {
        T? value = memoryCache.Get<T>(key);
        return Task.FromResult(value);
    }

    public Task SetAsync<T>(
        string key,
        T value,
        TimeSpan? expiration = null,
        CancellationToken cancellationToken = default)
    {
        memoryCache.Set(key, value, expiration ?? DefaultExpiration);
        return Task.CompletedTask;
    }

    public Task RemoveAsync(string key, CancellationToken cancellationToken = default)
    {
        memoryCache.Remove(key);
        return Task.CompletedTask;
    }
}
