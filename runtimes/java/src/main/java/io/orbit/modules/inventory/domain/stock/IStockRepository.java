package io.orbit.modules.inventory.domain.stock;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public interface IStockRepository {
    Optional<StockItem> getByProductId(UUID productId);

    Map<UUID, StockItem> getByProductIdsForUpdate(Collection<UUID> productIds);

    void insertStockItem(StockItem item);

    void updateStockItem(StockItem item);

    void insertMovement(StockMovement movement);
}
