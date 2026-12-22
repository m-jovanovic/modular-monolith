package auth

import (
	"sync"
	"time"
)

type cacheEntry struct {
	val       UserPermissions
	expiresAt time.Time
}

// Cache is a thread-safe in-memory TTL cache (used for 1-minute RBAC permission caching).
type Cache struct {
	mu         sync.Mutex
	items      map[string]cacheEntry
	generation uint64
}

func NewCache() *Cache {
	return &Cache{items: make(map[string]cacheEntry)}
}

// Get returns the current generation so a lookup that misses can safely fill the cache after reading SQL.
func (c *Cache) Get(key string) (UserPermissions, bool, uint64) {
	c.mu.Lock()
	defer c.mu.Unlock()
	entry, ok := c.items[key]
	if ok && !time.Now().Before(entry.expiresAt) {
		delete(c.items, key)
		return UserPermissions{}, false, c.generation
	}
	return entry.val, ok, c.generation
}

// SetIfCurrent skips in-flight fills across a role change. One generation avoids keeping a tombstone per identity.
func (c *Cache) SetIfCurrent(key string, val UserPermissions, ttl time.Duration, generation uint64) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if generation != c.generation {
		return
	}
	c.items[key] = cacheEntry{
		val:       val,
		expiresAt: time.Now().Add(ttl),
	}
}

func (c *Cache) Remove(key string) {
	c.mu.Lock()
	c.generation++
	delete(c.items, key)
	c.mu.Unlock()
}
