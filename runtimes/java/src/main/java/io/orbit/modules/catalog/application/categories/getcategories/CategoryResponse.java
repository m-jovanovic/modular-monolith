package io.orbit.modules.catalog.application.categories.getcategories;

import io.orbit.modules.catalog.application.abstractions.CategoryRow;
import java.time.Instant;
import java.util.UUID;

public record CategoryResponse(
        UUID id,
        String slug,
        String name,
        String description,
        int productCount,
        Instant createdAtUtc) {

    public static CategoryResponse fromRow(CategoryRow row) {
        return new CategoryResponse(
                row.id(), row.slug(), row.name(), row.description(), row.productCount(), row.createdAtUtc());
    }
}
