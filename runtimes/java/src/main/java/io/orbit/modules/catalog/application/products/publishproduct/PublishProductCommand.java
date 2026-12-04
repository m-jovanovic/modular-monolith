package io.orbit.modules.catalog.application.products.publishproduct;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record PublishProductCommand(UUID productId) implements ICommand<Void> {
}
