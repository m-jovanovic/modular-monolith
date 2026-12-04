package io.orbit.modules.users.application.abstractions;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record UserRow(
        UUID id,
        String email,
        String firstName,
        String lastName,
        boolean isActive,
        Instant createdAtUtc,
        List<String> roles) {
}
