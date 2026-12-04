package io.orbit.modules.catalog.application.abstractions;

import io.orbit.common.application.PagedList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ICatalogReadQueries {
    List<CategoryRow> findAllCategories();

    Optional<ProductRow> findProductById(UUID productId);

    PagedList<ProductRow> searchProducts(
            String searchPattern,
            UUID categoryId,
            String status,
            int page,
            int pageSize);
}
