package io.modularmonolith.common.application;

import java.time.Instant;

public interface IDateTimeProvider {
    Instant utcNow();
}
