package io.orbit.common.infrastructure;

import io.orbit.common.application.IDateTimeProvider;
import java.time.Instant;

public final class SystemDateTimeProvider implements IDateTimeProvider {
    @Override
    public Instant utcNow() {
        return Instant.now();
    }
}
