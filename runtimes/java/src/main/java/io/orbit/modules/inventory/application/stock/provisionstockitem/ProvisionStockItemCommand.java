package io.orbit.modules.inventory.application.stock.provisionstockitem;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record ProvisionStockItemCommand(
        UUID productId,
        String sku,
        String productName,
        int initialQuantity,
        int reorderThreshold) implements ICommand<Void> {
}
