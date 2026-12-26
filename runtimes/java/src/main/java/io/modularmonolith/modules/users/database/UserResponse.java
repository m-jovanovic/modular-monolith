package io.modularmonolith.modules.users.database;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record UserResponse(
        UUID id,
        String email,
        String firstName,
        String lastName,
        boolean isActive,
        Instant createdAtUtc,
        List<String> roles) {
}
