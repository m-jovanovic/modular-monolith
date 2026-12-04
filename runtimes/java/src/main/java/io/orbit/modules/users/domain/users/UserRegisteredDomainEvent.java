package io.orbit.modules.users.domain.users;

import io.orbit.common.domain.IDomainEvent;
import java.time.Instant;
import java.util.UUID;

public record UserRegisteredDomainEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID userId) implements IDomainEvent {

    public UserRegisteredDomainEvent(UUID userId, Instant occurredOnUtc) {
        this(UUID.randomUUID(), occurredOnUtc, userId);
    }
}
