package io.orbit.common.application;

import java.time.Instant;

public interface IDateTimeProvider {
    Instant utcNow();
}
