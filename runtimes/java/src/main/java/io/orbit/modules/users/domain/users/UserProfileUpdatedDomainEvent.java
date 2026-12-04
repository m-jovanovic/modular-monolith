package io.orbit.modules.users.domain.users;

import io.orbit.common.domain.IDomainEvent;
import java.time.Instant;
import java.util.UUID;

public record UserProfileUpdatedDomainEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID userId,
        String firstName,
        String lastName) implements IDomainEvent {

    public UserProfileUpdatedDomainEvent(UUID userId, String firstName, String lastName, Instant occurredOnUtc) {
        this(UUID.randomUUID(), occurredOnUtc, userId, firstName, lastName);
    }
}
