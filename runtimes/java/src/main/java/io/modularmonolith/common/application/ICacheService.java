package io.modularmonolith.common.application;

import java.time.Duration;
import java.util.Optional;

public interface ICacheService {
    <T> Optional<T> get(String key, Class<T> type);

    <T> void set(String key, T value, Duration ttl);

    void remove(String key);
}
