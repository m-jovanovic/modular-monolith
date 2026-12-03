package io.orbit.modules.users.integrationevents;

import io.orbit.common.application.IIntegrationEvent;
import java.time.Instant;
import java.util.UUID;

public record UserRegisteredIntegrationEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID userId,
        String email,
        String firstName,
        String lastName) implements IIntegrationEvent {
}
