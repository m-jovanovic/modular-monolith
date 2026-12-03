package io.orbit.common.application;

import java.time.Instant;
import java.util.UUID;

public interface IIntegrationEvent {
    UUID id();

    Instant occurredOnUtc();
}
