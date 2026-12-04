package io.orbit.modules.catalog.domain.categories;

import java.util.Optional;
import java.util.UUID;

public interface ICategoryRepository {
    Optional<Category> getCategoryById(UUID id);

    boolean existsBySlug(String slug);

    void insert(Category category);
}
