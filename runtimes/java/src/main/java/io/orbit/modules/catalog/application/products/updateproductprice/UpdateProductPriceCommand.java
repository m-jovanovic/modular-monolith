package io.orbit.modules.catalog.application.products.updateproductprice;

import io.orbit.common.application.ICommand;
import java.math.BigDecimal;
import java.util.UUID;

public record UpdateProductPriceCommand(UUID productId, BigDecimal unitPrice) implements ICommand<Void> {
}
