package io.orbit.modules.catalog.domain.products;

import java.util.Optional;
import java.util.UUID;

public interface IProductRepository {
    Optional<Product> getProductById(UUID id);

    boolean existsBySku(String sku);

    void insert(Product product);

    void update(Product product);
}
