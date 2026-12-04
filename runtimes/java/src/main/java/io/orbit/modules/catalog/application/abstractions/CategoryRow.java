package io.orbit.modules.catalog.application.abstractions;

import java.time.Instant;
import java.util.UUID;

public record CategoryRow(
        UUID id,
        String slug,
        String name,
        String description,
        int productCount,
        Instant createdAtUtc) {
}
