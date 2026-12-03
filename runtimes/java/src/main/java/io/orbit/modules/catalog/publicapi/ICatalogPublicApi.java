package io.orbit.modules.catalog.publicapi;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

public interface ICatalogPublicApi {
    record ProductSnapshot(
            UUID productId,
            String sku,
            String name,
            BigDecimal unitPrice,
            String currency,
            int weightGrams) {
    }

    Map<UUID, ProductSnapshot> getActiveProductsByIds(Collection<UUID> productIds);
}
