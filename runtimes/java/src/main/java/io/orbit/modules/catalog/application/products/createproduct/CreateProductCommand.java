package io.orbit.modules.catalog.application.products.createproduct;

import io.orbit.common.application.ICommand;
import java.math.BigDecimal;
import java.util.UUID;

public record CreateProductCommand(
        UUID categoryId,
        String sku,
        String name,
        String description,
        BigDecimal unitPrice,
        String currency,
        int weightGrams,
        int initialStockQuantity,
        int reorderThreshold,
        boolean publishImmediately) implements ICommand<UUID> {
}
