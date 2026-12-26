
/** The key an identity's permissions are cached under. */
export function permissionCacheKey(identityId: string): string {
  return `auth:permissions:${identityId}`;
}

interface CacheEntry {
  readonly value: unknown;
  readonly expiresAtMs: number;
}

export class InMemoryCacheService {
  private readonly store = new Map<string, CacheEntry>();
  private generation = 0;

  public async getOrLoad<T>(key: string, ttlMs: number, load: () => Promise<T | null>): Promise<T | null> {
    const cached = this.get<T>(key);
    if (cached !== undefined) return cached;

    // A role change during the database read must not let an old grant refill an evicted entry.
    const generation = this.generation;
    const value = await load();
    if (value !== null && generation === this.generation) {
      this.set(key, value, ttlMs);
    }
    return value;
  }

  public get<T>(key: string): T | undefined {
    const entry = this.store.get(key);
    if (!entry) {
      return undefined;
    }
    if (Date.now() >= entry.expiresAtMs) {
      this.store.delete(key);
      return undefined;
    }
    return entry.value as T;
  }

  public set<T>(key: string, value: T, ttlMs: number): void {
    this.store.set(key, {
      value,
      expiresAtMs: Date.now() + Math.max(1, ttlMs),
    });
  }

  public remove(key: string): void {
    this.generation++;
    this.store.delete(key);
  }
}

