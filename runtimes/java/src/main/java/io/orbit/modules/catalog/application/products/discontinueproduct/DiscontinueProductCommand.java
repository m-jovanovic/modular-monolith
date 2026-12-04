package io.orbit.modules.catalog.application.products.discontinueproduct;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record DiscontinueProductCommand(UUID productId) implements ICommand<Void> {
}
