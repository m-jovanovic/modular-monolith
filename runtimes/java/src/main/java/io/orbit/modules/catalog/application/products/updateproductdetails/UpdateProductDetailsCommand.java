package io.orbit.modules.catalog.application.products.updateproductdetails;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record UpdateProductDetailsCommand(
        UUID productId,
        String name,
        String description,
        int weightGrams) implements ICommand<Void> {
}
