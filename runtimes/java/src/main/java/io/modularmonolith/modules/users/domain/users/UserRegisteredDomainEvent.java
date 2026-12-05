package io.modularmonolith.modules.users.domain.users;

import io.modularmonolith.common.domain.IDomainEvent;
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
