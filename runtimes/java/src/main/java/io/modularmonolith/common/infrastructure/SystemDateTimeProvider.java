package io.modularmonolith.common.infrastructure;

import io.modularmonolith.common.application.IDateTimeProvider;
import java.time.Instant;

public final class SystemDateTimeProvider implements IDateTimeProvider {
    @Override
    public Instant utcNow() {
        return Instant.now();
    }
}
