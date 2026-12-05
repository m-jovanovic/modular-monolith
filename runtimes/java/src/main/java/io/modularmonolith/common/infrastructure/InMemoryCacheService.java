package io.modularmonolith.common.infrastructure;

import io.modularmonolith.common.application.ICacheService;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

public final class InMemoryCacheService implements ICacheService {
    private record CacheEntry(Object value, long expiresAtNanos) {
    }

    private final ConcurrentHashMap<String, CacheEntry> store = new ConcurrentHashMap<>();

    @Override
    public <T> Optional<T> get(String key, Class<T> type) {
        CacheEntry entry = store.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        if (System.nanoTime() > entry.expiresAtNanos()) {
            store.remove(key, entry);
            return Optional.empty();
        }
        if (type.isInstance(entry.value())) {
            return Optional.of(type.cast(entry.value()));
        }
        return Optional.empty();
    }

    @Override
    public <T> void set(String key, T value, Duration ttl) {
        long expires = System.nanoTime() + ttl.toNanos();
        store.put(key, new CacheEntry(value, expires));
    }

    @Override
    public void remove(String key) {
        store.remove(key);
    }
}
