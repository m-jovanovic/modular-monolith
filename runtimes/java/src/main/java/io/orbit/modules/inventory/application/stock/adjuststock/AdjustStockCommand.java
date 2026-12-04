package io.orbit.modules.inventory.application.stock.adjuststock;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record AdjustStockCommand(
        UUID productId,
        int quantityDelta,
        Integer reorderThreshold,
        String reason) implements ICommand<Void> {
}
